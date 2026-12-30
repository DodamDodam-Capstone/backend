package com.dodamdodam.backend.conversation.api;

import com.dodamdodam.backend.conversation.exception.ConversationException;
import jakarta.servlet.MultipartConfigElement;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.function.LongSupplier;
import org.apache.catalina.connector.Request;
import org.apache.catalina.connector.Response;
import org.apache.catalina.valves.ValveBase;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/** 지연 multipart 파싱 뒤 길이 미지정 음성 요청의 전체 바이트를 확인한다. */
@Component
class VoiceMultipartRequestLimit implements WebServerFactoryCustomizer<TomcatServletWebServerFactory> {

    private static final String BODY_BYTES_READ = VoiceMultipartRequestLimit.class.getName() + ".bodyBytesRead";
    private final long maxRequestSize;

    /** 서블릿 multipart 파서와 동일한 요청 한도를 사용한다. */
    VoiceMultipartRequestLimit(ObjectProvider<MultipartConfigElement> multipartConfig) {
        var config = multipartConfig.getIfAvailable();
        this.maxRequestSize = config == null ? -1 : config.getMaxRequestSize();
    }

    /** 파서가 직접 읽은 본문까지 셀 수 있도록 Tomcat의 바이트 수를 연결한다. */
    @Override
    public void customize(TomcatServletWebServerFactory factory) {
        factory.addContextValves(new ValveBase(true) {
            /** 인증과 슬롯 검사 전에는 카운터만 연결하고 본문을 읽지 않는다. */
            @Override
            public void invoke(Request request, Response response) throws IOException, ServletException {
                if (maxRequestSize >= 0 && request.getContentLengthLong() < 0
                        && StringUtils.startsWithIgnoreCase(request.getContentType(), "multipart/")) {
                    request.setAttribute(BODY_BYTES_READ, (LongSupplier) request.getCoyoteRequest()::getBytesRead);
                }
                getNext().invoke(request, response);
            }
        });
    }

    /** 파싱 완료 후 마지막 multipart 경계 뒤까지 고정 버퍼로 읽어 전체 한도를 검사한다. */
    void verifyRemainingBody(HttpServletRequest request) throws IOException {
        if (maxRequestSize < 0 || request.getContentLengthLong() >= 0) {
            return;
        }
        var bytesRead = (LongSupplier) request.getAttribute(BODY_BYTES_READ);
        var input = request.getInputStream();
        var buffer = new byte[8192];
        // Tomcat은 파서가 미리 읽어 둔 바이트도 이미 집계하므로 별도로 더하지 않는다.
        while (bytesRead.getAsLong() <= maxRequestSize) {
            if (input.read(buffer) == -1) {
                return;
            }
        }
        throw ConversationException.audioTooLarge();
    }
}
