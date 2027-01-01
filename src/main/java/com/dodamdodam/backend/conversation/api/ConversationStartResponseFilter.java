package com.dodamdodam.backend.conversation.api;

import com.dodamdodam.backend.auth.session.AuthStateUnavailableException;
import com.dodamdodam.backend.auth.session.AuthenticatedSession;
import com.dodamdodam.backend.auth.session.AuthenticatedSessionService;
import com.dodamdodam.backend.auth.session.SessionCookieRenewalFilter;
import com.dodamdodam.backend.auth.session.SessionCookieRenewalFilter.InvalidSessionException;
import com.dodamdodam.backend.child.api.ChildExceptionHandler;
import com.dodamdodam.backend.child.exception.ChildException;
import com.dodamdodam.backend.conversation.application.ConversationService;
import com.dodamdodam.backend.conversation.exception.ConversationException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.NullMarked;
import org.springframework.boot.security.autoconfigure.web.servlet.SecurityFilterProperties;
import org.springframework.core.Ordered;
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

/** 인증 문맥이 유지되는 보안 체인의 하위에서 시작 성공 응답만 전송 전에 보호한다. */
@Component
@NullMarked
public class ConversationStartResponseFilter extends OncePerRequestFilter implements Ordered {

    private static final String RESPONSE_ACCESS = ConversationStartResponseFilter.class.getName() + ".access";
    private static final RequestMatcher START = PathPatternRequestMatcher.withDefaults()
            .matcher(HttpMethod.POST, "/api/v1/children/{childId}/conversations");

    private final int order;
    private final AuthenticatedSessionService authentication;
    private final ConversationService conversations;
    private final ConversationExceptionHandler conversationErrors;
    private final ChildExceptionHandler childErrors;
    private final JsonMapper json;

    /** 기존 필터 순서는 유지하고 Security 위임 필터 바로 뒤에 한 번 등록한다. */
    public ConversationStartResponseFilter(SecurityFilterProperties security,
            AuthenticatedSessionService authentication, ConversationService conversations,
            ConversationExceptionHandler conversationErrors, ChildExceptionHandler childErrors, JsonMapper json) {
        this.order = Math.addExact(security.getOrder(), 1);
        this.authentication = authentication;
        this.conversations = conversations;
        this.conversationErrors = conversationErrors;
        this.childErrors = childErrors;
        this.json = json;
    }

    /** 보안 체인이 다음 서블릿 필터를 호출하는 동안에만 현재 인증 문맥을 사용한다. */
    @Override
    public int getOrder() {
        return order;
    }

    /** 시작 성공 후 서버가 검증한 문맥과 반환할 대화만 요청 범위에 기록한다. */
    static void protect(HttpServletRequest request, AuthenticatedSession session, UUID childId,
            UUID clientRequestId, UUID conversationId) {
        request.setAttribute(RESPONSE_ACCESS, new ResponseAccess(session, childId, clientRequestId, conversationId));
    }

    /** Part 1과 다른 Part 2 경로의 응답은 감싸거나 재검사하지 않는다. */
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !START.matches(request);
    }

    /** 보안 문맥이 남아 있을 때 로그인만 대조하고 시작 성공 본문은 쿠키 갱신까지 보류한다. */
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {
        var cached = new ContentCachingResponseWrapper(response);
        try {
            filterChain.doFilter(request, cached);
            if ((cached.getStatus() != 200 && cached.getStatus() != 201)
                    || !(request.getAttribute(RESPONSE_ACCESS) instanceof ResponseAccess expected)) {
                cached.copyBodyToResponse();
                return;
            }
            String sessionId;
            try {
                var current = authentication.requireAuthenticatedSession(request);
                var session = request.getSession(false);
                if (!expected.session().equals(current) || session == null) {
                    throw new InsufficientAuthenticationException("로그인이 필요합니다.");
                }
                sessionId = session.getId();
            }
            catch (RuntimeException rejection) {
                reject(response, rejection);
                return;
            }
            SessionCookieRenewalFilter.afterRenewal(cached, () -> {
                try {
                    conversations.verifyStartResponse(expected.session(), expected.childId(),
                            expected.clientRequestId(), expected.conversationId(), sessionId);
                }
                catch (RuntimeException rejection) {
                    reject((HttpServletResponse) cached.getResponse(), rejection);
                    return;
                }
                cached.copyBodyToResponse();
            });
        }
        finally {
            request.removeAttribute(RESPONSE_ACCESS);
        }
    }

    /** 생성·재전송의 성공 헤더와 본문을 버리고 기존 인증 또는 업무 오류로 응답한다. */
    private void reject(HttpServletResponse response, RuntimeException rejection) throws IOException {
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

    /** requestId·no-store·CORS는 유지하고 성공 길이·Location·인증 갱신 쿠키를 제거한다. */
    static void clearSuccess(HttpServletResponse response) {
        var headers = new LinkedHashMap<String, List<String>>();
        for (var name : response.getHeaderNames()) {
            if (name.equalsIgnoreCase("Content-Length") || name.equalsIgnoreCase("Content-Type")
                    || name.equalsIgnoreCase("Location")) {
                continue;
            }
            headers.put(name, response.getHeaders(name).stream()
                    .filter(value -> !name.equalsIgnoreCase("Set-Cookie") || !value.startsWith("JSESSIONID=")).toList());
        }
        // Writer/OutputStream 선택도 초기화해 오류 JSON에 성공 본문이 섞이지 않게 한다.
        response.reset();
        headers.forEach((name, values) -> values.forEach(value -> response.addHeader(name, value)));
    }

    private record ResponseAccess(AuthenticatedSession session, UUID childId, UUID clientRequestId, UUID conversationId) { }
}
