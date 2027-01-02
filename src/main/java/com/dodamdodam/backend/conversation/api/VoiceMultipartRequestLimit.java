package com.dodamdodam.backend.conversation.api;

import com.dodamdodam.backend.conversation.exception.ConversationException;
import jakarta.servlet.MultipartConfigElement;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.Part;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import org.apache.catalina.connector.Request;
import org.apache.catalina.connector.Response;
import org.apache.catalina.valves.ValveBase;
import org.apache.coyote.InputBuffer;
import org.apache.tomcat.util.buf.MessageBytes;
import org.apache.tomcat.util.net.ApplicationBufferHandler;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.util.UriUtils;

/** 지연 multipart 파싱 중 원본 파트 수와 길이 미지정 요청의 전체 바이트를 확인한다. */
@Component
class VoiceMultipartRequestLimit implements WebServerFactoryCustomizer<TomcatServletWebServerFactory> {

    private static final String REQUEST_BODY = VoiceMultipartRequestLimit.class.getName() + ".requestBody";
    private final long maxRequestSize;

    /** 서블릿 multipart 파서와 동일한 요청 한도를 사용한다. */
    VoiceMultipartRequestLimit(ObjectProvider<MultipartConfigElement> multipartConfig) {
        var config = multipartConfig.getIfAvailable();
        this.maxRequestSize = config == null ? -1 : config.getMaxRequestSize();
    }

    /** getParts()가 서블릿 래퍼를 거치지 않고 읽는 Tomcat 입력에 연결한다. */
    @Override
    public void customize(TomcatServletWebServerFactory factory) {
        factory.addContextValves(new ValveBase(true) {
            /** 인증과 슬롯 검사 전에는 요청 참조만 전달하고 본문을 읽지 않는다. */
            @Override
            public void invoke(Request request, Response response) throws IOException, ServletException {
                if (StringUtils.startsWithIgnoreCase(request.getContentType(), "multipart/")) {
                    request.setAttribute(REQUEST_BODY, request);
                }
                getNext().invoke(request, response);
            }
        });
    }

    /** 로그인과 업로드 슬롯 확보 후 서블릿 파서와 같은 경계값으로 파트 수를 센다. */
    PartCounter observeParts(HttpServletRequest request) {
        if (!(request.getAttribute(VoiceMultipartHeaders.BOUNDARY_ATTRIBUTE) instanceof String boundary)) {
            throw ConversationException.validation("body");
        }
        var source = (Request) request.getAttribute(REQUEST_BODY);
        return new PartCounter(source.getCoyoteRequest(), boundary, source.getConnector().getMaxPartHeaderSize());
    }

    /** Tomcat이 파트를 읽기 전에 구분자와 파트 헤더를 정규화하고 원본 바이트를 센다. */
    final class PartCounter implements InputBuffer, AutoCloseable {
        private final org.apache.coyote.Request request;
        private final InputBuffer original;
        private final MessageBytes originalContentType;
        private final VoiceMultipartBody body;
        private long rawBytes;

        /** 확인된 경계값을 원본 검사와 Tomcat 파싱에 함께 전달한다. */
        PartCounter(org.apache.coyote.Request request, String boundary, int maxHeaderSize) {
            this.request = request;
            this.original = request.getInputBuffer();
            this.rawBytes = request.getBytesRead();
            this.originalContentType = request.contentType();
            this.body = new VoiceMultipartBody(boundary, maxHeaderSize);
            // 원래 문자셋을 먼저 확정한다. Tomcat 내부 파서에는 메일 헤더 디코딩을 거치지 않는 경계만 전달한다.
            request.getCharsetHolder();
            var parserType = MessageBytes.newInstance();
            parserType.setString("multipart/form-data; boundary*=US-ASCII''"
                    + UriUtils.encode(boundary, StandardCharsets.US_ASCII));
            request.setContentType(parserType);
            request.setInputBuffer(this);
        }

        /** Coyote에는 공백 제거 후 길이가 집계되므로 원본 크기를 먼저 검사한다. */
        @Override
        public int doRead(ApplicationBufferHandler handler) throws IOException {
            while (true) {
                int read = original.doRead(handler);
                if (read <= 0) {
                    return read;
                }
                rawBytes += read;
                if (maxRequestSize >= 0 && rawBytes > maxRequestSize) {
                    throw ConversationException.audioTooLarge();
                }
                var bytes = body.normalize(handler.getByteBuffer(), rawBytes);
                if (bytes.hasRemaining()) {
                    handler.setByteBuffer(bytes);
                    return bytes.remaining();
                }
                // 설명문, 구분자 공백 또는 미완성 헤더만 읽었으면 다음 조각을 확인한다.
            }
        }

        /** 읽기 가능 여부는 기존 커넥터의 판단을 유지한다. */
        @Override
        public int available() {
            return original.available();
        }

        /** 청크 요청은 전체 크기를, 고정 길이 요청도 파서가 남긴 종료 줄까지는 확인한다. */
        void verify(HttpServletRequest servletRequest, Collection<Part> parts) throws IOException {
            boolean checkEpilogue = maxRequestSize >= 0 && servletRequest.getContentLengthLong() < 0;
            if (checkEpilogue || body.needsClosingLine()) {
                var input = servletRequest.getInputStream();
                var buffer = new byte[8192];
                while (checkEpilogue || body.needsClosingLine()) {
                    if (input.read(buffer) == -1) {
                        break;
                    }
                }
            }
            if (!body.matches(parts)) {
                throw ConversationException.validation("body");
            }
        }

        /** 파싱 실패 시에도 원래 Content-Type과 입력 버퍼를 복구한다. */
        @Override
        public void close() {
            request.setInputBuffer(original);
            request.setContentType(originalContentType);
        }
    }
}
