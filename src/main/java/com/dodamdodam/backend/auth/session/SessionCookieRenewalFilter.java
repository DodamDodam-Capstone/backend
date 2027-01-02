package com.dodamdodam.backend.auth.session;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.HttpCookie;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.web.util.OnCommittedResponseWrapper;
import org.springframework.session.Session;
import org.springframework.session.web.http.CookieSerializer;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ContentCachingResponseWrapper;
import org.springframework.web.util.WebUtils;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 2)
@NullMarked
public class SessionCookieRenewalFilter extends OncePerRequestFilter {

    private final CookieSerializer cookies;
    private final AuthenticatedSessionService authentication;

    /** 서버 쿠키 설정을 반영한 직렬화기와 공통 저장 세션 검증 서비스를 연결한다. */
    public SessionCookieRenewalFilter(@Qualifier("cookieSerializer") CookieSerializer cookies,
                                     AuthenticatedSessionService authentication) {
        this.cookies = cookies;
        this.authentication = authentication;
    }

    /** 보관한 본문을 세션 저장과 쿠키 갱신 뒤에 검증한다. 갱신 필터가 없으면 바로 검증한다. */
    public static void afterRenewal(ContentCachingResponseWrapper cached, DeferredResponse writer) throws IOException {
        var renewal = WebUtils.getNativeResponse(cached, RenewalResponse.class);
        if (renewal == null) {
            writer.write();
            return;
        }
        if (renewal.deferred != null) {
            throw new IllegalStateException("이미 보류한 응답이 있습니다.");
        }
        renewal.deferred = () -> {
            // 이미 반환한 보안·세션 필터의 커밋 콜백을 다시 실행하지 않고 같은 본문 캐시를 사용한다.
            cached.setResponse(renewal.response);
            writer.write();
        };
    }

    /** 일반 응답은 커밋 콜백에서, 보관된 응답은 하위 필터 반환 후 갱신한다. */
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        var wrapped = new RenewalResponse(request, response);
        filterChain.doFilter(request, wrapped);
        if (!response.isCommitted()) {
            renew(request, response);
            if (wrapped.deferred != null) {
                wrapped.deferred.write();
            }
        }
    }

    /** native 세션·업무 문맥 재검사 뒤 쿠키를 갱신하며 확인 장애는 인증 오류로 전달한다. */
    private void renew(HttpServletRequest request, HttpServletResponse response) {
        var marker = request.getAttribute(AuthenticatedSessionService.COOKIE_RENEWAL);
        request.removeAttribute(AuthenticatedSessionService.COOKIE_RENEWAL);
        if (!(marker instanceof AuthenticatedSessionService.CookieRenewal(var sessionId, var context))
                || response.getStatus() >= 400) {
            return;
        }
        var headers = response.getHeaders("Set-Cookie");
        if (headers.stream().filter(value -> value.startsWith("JSESSIONID="))
                .flatMap(value -> HttpCookie.parse(value).stream()).anyMatch(cookie -> cookie.getMaxAge() == 0)) return;

        Session stored;
        try {
            stored = authentication.requireCurrentStoredSession(sessionId, context);
        }
        catch (AuthenticationException exception) {
            // 기존 본문에 오류를 덧붙이지 않도록 Security 바깥의 오류 필터에서 처리한다.
            throw new InvalidSessionException();
        }
        if (!stored.getMaxInactiveInterval().isNegative()) return;

        var otherCookies = headers.stream().filter(value -> !value.startsWith("JSESSIONID=")).toList();
        response.setHeader("Set-Cookie", null);
        otherCookies.forEach(value -> response.addHeader("Set-Cookie", value));
        var value = new CookieSerializer.CookieValue(request, response, sessionId);
        value.setCookieMaxAge(31536000);
        cookies.writeCookieValue(value);
    }

    /** 갱신 후 바깥 응답에 최종 검증 결과만 쓴다. */
    @FunctionalInterface
    public interface DeferredResponse {
        void write() throws IOException;
    }

    /** 일반 응답의 커밋 콜백과 보관 응답의 요청별 전송 작업을 유지한다. */
    private final class RenewalResponse extends OnCommittedResponseWrapper {
        private final HttpServletRequest request;
        private final HttpServletResponse response;
        private @Nullable DeferredResponse deferred;

        /** Spring Session과 보안 필터 바깥의 응답으로 쿠키를 기록한다. */
        private RenewalResponse(HttpServletRequest request, HttpServletResponse response) {
            super(response);
            this.request = request;
            this.response = response;
        }

        /** 하위 커밋 콜백이 일반 응답을 전송할 때 기존 쿠키 갱신 정책을 적용한다. */
        @Override
        protected void onResponseCommitted() {
            renew(request, response);
        }
    }

    /** MVC가 소비하지 않고 외곽 필터의 본문 초기화·401 변환으로 넘겨야 하는 재검사 실패다. */
    public static class InvalidSessionException extends RuntimeException { }
}
