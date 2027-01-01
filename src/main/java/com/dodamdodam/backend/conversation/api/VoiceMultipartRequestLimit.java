package com.dodamdodam.backend.conversation.api;

import com.dodamdodam.backend.conversation.exception.ConversationException;
import jakarta.servlet.MultipartConfigElement;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import org.apache.catalina.connector.Request;
import org.apache.catalina.connector.Response;
import org.apache.catalina.valves.ValveBase;
import org.apache.coyote.InputBuffer;
import org.apache.tomcat.util.buf.MessageBytes;
import org.apache.tomcat.util.net.ApplicationBufferHandler;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.core.io.buffer.DataBufferMatcher;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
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
                    request.setAttribute(REQUEST_BODY, request.getCoyoteRequest());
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
        return new PartCounter((org.apache.coyote.Request) request.getAttribute(REQUEST_BODY), boundary);
    }

    /** 파싱 완료 후 마지막 multipart 경계 뒤까지 고정 버퍼로 읽어 전체 한도를 검사한다. */
    void verifyRemainingBody(HttpServletRequest request) throws IOException {
        if (maxRequestSize < 0 || request.getContentLengthLong() >= 0) {
            return;
        }
        var body = (org.apache.coyote.Request) request.getAttribute(REQUEST_BODY);
        var input = request.getInputStream();
        var buffer = new byte[8192];
        // Tomcat은 파서가 미리 읽어 둔 바이트도 이미 집계하므로 별도로 더하지 않는다.
        while (body.getBytesRead() <= maxRequestSize) {
            if (input.read(buffer) == -1) {
                return;
            }
        }
        throw ConversationException.audioTooLarge();
    }

    /** Tomcat이 필드명 없는 파트를 버리기 전, 본문을 복사하지 않고 경계만 관찰한다. */
    static final class PartCounter implements InputBuffer, AutoCloseable {
        private final org.apache.coyote.Request request;
        private final InputBuffer original;
        private final MessageBytes originalContentType;
        private final DataBufferMatcher following;
        private DataBufferMatcher matcher;
        private int count;
        private boolean closed;

        /** 첫 경계에는 앞줄이 필요 없고 이후 경계는 CRLF 다음에서만 시작한다. */
        PartCounter(org.apache.coyote.Request request, String boundary) {
            this.request = request;
            this.original = request.getInputBuffer();
            this.originalContentType = request.contentType();
            var marker = "--" + boundary;
            this.matcher = delimiters(marker);
            this.following = delimiters("\r\n" + marker);
            // 원래 문자셋을 먼저 확정한다. Tomcat 내부 파서에는 메일 헤더 디코딩을 거치지 않는 경계만 전달한다.
            request.getCharsetHolder();
            var parserType = MessageBytes.newInstance();
            parserType.setString("multipart/form-data; boundary*=US-ASCII''"
                    + UriUtils.encode(boundary, StandardCharsets.US_ASCII));
            request.setContentType(parserType);
            request.setInputBuffer(this);
        }

        /** 컨테이너가 읽은 바이트만 관찰하며 별도 선행 읽기를 하지 않는다. */
        @Override
        public int doRead(ApplicationBufferHandler handler) throws IOException {
            int read = original.doRead(handler);
            if (read > 0 && !closed) {
                observe(handler.getByteBuffer());
            }
            return read;
        }

        /** 읽기 가능 여부는 기존 커넥터의 판단을 유지한다. */
        @Override
        public int available() {
            return original.available();
        }

        /** Tomcat이 허용하는 두 줄바꿈과 종료 경계를 버퍼 사이에서도 구별한다. */
        private static DataBufferMatcher delimiters(String marker) {
            return DataBufferMatcher.of((marker + "\r\n").getBytes(StandardCharsets.ISO_8859_1),
                    (marker + "\n").getBytes(StandardCharsets.ISO_8859_1),
                    (marker + "--").getBytes(StandardCharsets.ISO_8859_1));
        }

        /** 원래 입력의 위치는 유지하고 종료 경계 이후의 epilogue는 제외한다. */
        private void observe(ByteBuffer bytes) {
            var data = DefaultDataBufferFactory.sharedInstance.wrap(bytes);
            int end;
            while ((end = matcher.match(data)) >= 0) {
                if (data.getByte(end) == '-') {
                    closed = true;
                    return;
                }
                count++;
                matcher = following;
                data.readPosition(end + 1);
            }
        }

        /** 원본과 파서가 반환한 파트 수가 같은지 확인한다. */
        boolean matches(int parsed) {
            return closed && count == parsed;
        }

        /** 파싱 실패 시에도 원래 Content-Type과 입력 버퍼를 복구한다. */
        @Override
        public void close() {
            request.setInputBuffer(original);
            request.setContentType(originalContentType);
        }
    }
}
