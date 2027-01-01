package com.dodamdodam.backend.home.api;

import com.dodamdodam.backend.auth.session.AuthStateUnavailableException;
import com.dodamdodam.backend.auth.session.AuthenticatedSession;
import com.dodamdodam.backend.auth.session.AuthenticatedSessionService;
import com.dodamdodam.backend.auth.session.SessionCookieRenewalFilter;
import com.dodamdodam.backend.auth.session.SessionCookieRenewalFilter.InvalidSessionException;
import com.dodamdodam.backend.child.api.ChildExceptionHandler;
import com.dodamdodam.backend.child.exception.ChildException;
import com.dodamdodam.backend.conversation.api.ConversationExceptionHandler;
import com.dodamdodam.backend.conversation.exception.ConversationException;
import com.dodamdodam.backend.home.application.ChildHomeService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.jspecify.annotations.NullMarked;
import org.springframework.boot.security.autoconfigure.web.servlet.SecurityFilterProperties;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.InsufficientAuthenticationException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ContentCachingResponseWrapper;
import tools.jackson.databind.json.JsonMapper;

/** 홈 성공 본문을 보류하고 현재 인증·상태로 다시 만든 응답만 전달한다. */
@Component
@NullMarked
public class ChildHomeResponseFilter extends OncePerRequestFilter implements Ordered {

    private static final String RESPONSE_ACCESS = ChildHomeResponseFilter.class.getName() + ".access";
    private static final RequestMatcher HOME = PathPatternRequestMatcher.withDefaults()
            .matcher("/api/v1/children/{childId}/home");
    private final int order;
    private final AuthenticatedSessionService authentication;
    private final ChildHomeService homes;
    private final ChildExceptionHandler childErrors;
    private final ConversationExceptionHandler conversationErrors;
    private final JsonMapper json;

    /** Security 아래에 한 번 등록하며 기존 시작 필터와 보안 체인의 순서는 유지한다. */
    public ChildHomeResponseFilter(SecurityFilterProperties security, AuthenticatedSessionService authentication,
            ChildHomeService homes, ChildExceptionHandler childErrors, ConversationExceptionHandler conversationErrors,
            JsonMapper json) {
        this.order = Math.addExact(security.getOrder(), 2);
        this.authentication = authentication;
        this.homes = homes;
        this.childErrors = childErrors;
        this.conversationErrors = conversationErrors;
        this.json = json;
    }

    /** 보안 체인이 유지되는 하위 서블릿 필터 위치를 사용한다. */
    @Override
    public int getOrder() {
        return order;
    }

    /** Controller의 조회가 성공한 경우에만 서버가 검증한 문맥을 요청 범위에 기록한다. */
    static void protect(HttpServletRequest request, AuthenticatedSession session, UUID childId) {
        request.setAttribute(RESPONSE_ACCESS, new ResponseAccess(session, childId));
    }

    /** 정확한 홈 경로의 GET과 HEAD 응답만 감싼다. */
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        var method = request.getMethod();
        return !(HttpMethod.GET.matches(method) || HttpMethod.HEAD.matches(method)) || !HOME.matches(request);
    }

    /** 동기 MVC 본문을 보류하고 성공 표식이 있는 200만 최신 JSON으로 교체한다. */
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        var cached = new ContentCachingResponseWrapper(response);
        try {
            chain.doFilter(request, cached);
            var access = request.getAttribute(RESPONSE_ACCESS);
            // 표식은 재조회 전에 소비하며 서비스를 Java로 호출하므로 요청을 재디스패치하지 않는다.
            request.removeAttribute(RESPONSE_ACCESS);
            boolean head = HttpMethod.HEAD.matches(request.getMethod());
            if (cached.getStatus() == 200 && access instanceof ResponseAccess expected) {
                String sessionId;
                try {
                    sessionId = currentSessionId(request, expected);
                }
                catch (RuntimeException rejection) {
                    reject(cached, rejection);
                    send(cached, head);
                    return;
                }
                SessionCookieRenewalFilter.afterRenewal(cached, () -> writeLatest(cached, expected, sessionId, head));
            } else {
                send(cached, head);
            }
        }
        catch (ServletException | IOException | RuntimeException failure) {
            if (!response.isCommitted()) {
                clearSuccess(cached);
            }
            throw failure;
        }
        finally {
            request.removeAttribute(RESPONSE_ACCESS);
        }
    }

    /** HEAD는 최종 표현의 길이만 전달하고 GET은 보류한 본문도 전송한다. */
    private void send(ContentCachingResponseWrapper cached, boolean head) throws IOException {
        if (!head) {
            cached.copyBodyToResponse();
            return;
        }
        var response = (HttpServletResponse) cached.getResponse();
        if (response.isCommitted() || response.getHeader(HttpHeaders.TRANSFER_ENCODING) != null) {
            return;
        }
        int size = cached.getContentSize();
        // 서블릿이 본문 없이 길이만 기록한 경우에도 그 값을 보존한다.
        var length = size > 0 ? Integer.toString(size) : cached.getHeader(HttpHeaders.CONTENT_LENGTH);
        if (length != null) {
            response.setHeader(HttpHeaders.CONTENT_LENGTH, length);
        }
    }

    /** 보안 체인이 반환되기 전에 최초 로그인과 일치하는 요청의 세션 ID를 확보한다. */
    private String currentSessionId(HttpServletRequest request, ResponseAccess expected) {
        var current = authentication.requireAuthenticatedSession(request);
        if (!expected.session().equals(current)) {
            throw new InsufficientAuthenticationException("로그인이 필요합니다.");
        }
        var session = request.getSession(false);
        if (session == null) {
            throw new InsufficientAuthenticationException("로그인이 필요합니다.");
        }
        return session.getId();
    }

    /** 쿠키 갱신 중 달라진 대화와 연결 상태를 홈 본문과 HEAD 길이에 반영한다. */
    private void writeLatest(ContentCachingResponseWrapper cached, ResponseAccess expected, String sessionId,
                             boolean head) throws IOException {
        try {
            // 요청 캐시에만 남은 세션으로 발화 만료·대화 종료 정리 Tx가 실행되지 않게 한다.
            authentication.requireCurrentStoredSession(sessionId, expected.session());
            var latest = homes.getHome(expected.session(), expected.childId(), sessionId);
            var body = json.writeValueAsBytes(Map.of("data", latest));
            cached.resetBuffer();
            cached.setCharacterEncoding(StandardCharsets.UTF_8.name());
            cached.setContentType(MediaType.APPLICATION_JSON_VALUE);
            cached.setContentLength(body.length);
            cached.getOutputStream().write(body);
        }
        catch (RuntimeException rejection) {
            reject(cached, rejection);
        }
        send(cached, head);
    }

    /** 인증 실패는 기존 외곽 필터로 넘기고 업무·직렬화 실패는 기존 오류 envelope로 처리한다. */
    private void reject(ContentCachingResponseWrapper response, RuntimeException rejection) throws IOException {
        clearSuccess(response);
        if (rejection instanceof AuthenticationException) {
            throw new InvalidSessionException();
        }
        if (rejection instanceof AuthStateUnavailableException unavailable) {
            throw unavailable;
        }
        var error = rejection instanceof ChildException child
                ? childErrors.handle(child, response)
                : conversationErrors.handle(rejection instanceof ConversationException conversation
                        ? conversation : new ConversationException(rejection), response);
        response.setStatus(error.getStatusCode().value());
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        json.writeValue(response.getOutputStream(), error.getBody());
    }

    /** 공통 헤더·다른 쿠키는 유지하고 성공 본문·길이·Location·인증 갱신 쿠키는 비운다. */
    private void clearSuccess(HttpServletResponse response) {
        var headers = new LinkedHashMap<String, List<String>>();
        for (var name : response.getHeaderNames()) {
            if (name.equalsIgnoreCase("Content-Length") || name.equalsIgnoreCase("Content-Type")
                    || name.equalsIgnoreCase("Location")) {
                continue;
            }
            headers.put(name, response.getHeaders(name).stream()
                    .filter(value -> !name.equalsIgnoreCase("Set-Cookie") || !value.startsWith("JSESSIONID=")).toList());
        }
        response.reset();
        // 캐시 wrapper의 길이 필드는 reset과 별도로 비워 이전 길이를 복원하지 않게 한다.
        response.setHeader("Content-Length", null);
        headers.forEach((name, values) -> values.forEach(value -> response.addHeader(name, value)));
    }

    private record ResponseAccess(AuthenticatedSession session, UUID childId) { }
}
