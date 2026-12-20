package com.dodamdodam.backend.conversation.api;

import com.dodamdodam.backend.auth.session.AuthStateUnavailableException;
import com.dodamdodam.backend.auth.session.AuthenticatedSession;
import com.dodamdodam.backend.auth.session.AuthenticatedSessionService;
import com.dodamdodam.backend.auth.session.SessionCookieRenewalFilter.InvalidSessionException;
import com.dodamdodam.backend.child.api.ChildExceptionHandler;
import com.dodamdodam.backend.child.exception.ChildException;
import com.dodamdodam.backend.conversation.application.ConversationResumeService;
import com.dodamdodam.backend.conversation.exception.ConversationException;
import io.micrometer.observation.ObservationRegistry;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.regex.Pattern;
import org.jspecify.annotations.NullMarked;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.security.autoconfigure.web.servlet.SecurityFilterProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.InsufficientAuthenticationException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.web.firewall.CompositeRequestRejectedHandler;
import org.springframework.security.web.firewall.HttpStatusRequestRejectedHandler;
import org.springframework.security.web.firewall.ObservationMarkingRequestRejectedHandler;
import org.springframework.security.web.firewall.RequestRejectedHandler;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ContentCachingResponseWrapper;
import tools.jackson.databind.json.JsonMapper;

/** 인증 이후 본문을 검사하고 재개 권한이 확인될 때까지 전체 발화의 전송을 보류한다. */
@Component
@NullMarked
public class ConversationResumeResponseFilter extends OncePerRequestFilter implements Ordered {

    static final String PATH = "/api/v1/children/{childId}/conversations/{conversationId}/resume";
    private static final RequestMatcher RESUME = PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, PATH);
    private static final String RESPONSE_ACCESS = ConversationResumeResponseFilter.class.getName() + ".access";
    private static final Pattern RAW_PATH = Pattern.compile("/api/v1/children/([^/]+)/conversations/([^/]+)/resume");
    private static final Pattern NEWLINE = Pattern.compile("%0[aAdD]|[\\r\\n]");
    private final int order;
    private final AuthenticatedSessionService authentication;
    private final ConversationResumeService resumes;
    private final ChildExceptionHandler childErrors;
    private final ConversationExceptionHandler conversationErrors;
    private final JsonMapper json;

    /** Security가 인증을 마친 뒤 MVC에 진입하기 직전에 본문을 검사한다. */
    public ConversationResumeResponseFilter(SecurityFilterProperties security, AuthenticatedSessionService authentication,
            ConversationResumeService resumes, ChildExceptionHandler childErrors,
            ConversationExceptionHandler conversationErrors, JsonMapper json) {
        this.order = Math.addExact(security.getOrder(), 1);
        this.authentication = authentication;
        this.resumes = resumes;
        this.childErrors = childErrors;
        this.conversationErrors = conversationErrors;
        this.json = json;
    }

    /** 보안 필터의 설정 순서를 따른다. */
    @Override
    public int getOrder() {
        return order;
    }

    /** 재개 트랜잭션이 성공한 경우에만 검증된 식별자를 요청에 남긴다. */
    static void protect(HttpServletRequest request, AuthenticatedSession session, UUID childId, UUID conversationId) {
        request.setAttribute(RESPONSE_ACCESS, new ResponseAccess(session, childId, conversationId));
    }

    /** 이어하기 POST 이외의 요청은 본문을 읽거나 감싸지 않는다. */
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !RESUME.matches(request);
    }

    /** 방화벽이 MVC 전에 거부한 개행만 필드 오류로 표시한다. 다른 거부와 관측은 그대로 유지한다. */
    @Bean
    RequestRejectedHandler resumeRequestRejectedHandler(ObjectProvider<ObservationRegistry> registries) {
        var observations = registries.getIfUnique(() -> ObservationRegistry.NOOP);
        var fallback = new HttpStatusRequestRejectedHandler();
        return new CompositeRequestRejectedHandler(new ObservationMarkingRequestRejectedHandler(observations),
                (request, response, failure) -> {
                    var uri = request.getRequestURI();
                    var context = request.getContextPath();
                    var path = RAW_PATH.matcher(uri.startsWith(context) ? uri.substring(context.length()) : uri);
                    if ("POST".equals(request.getMethod()) && path.matches()) {
                        if (NEWLINE.matcher(path.group(1)).find()) {
                            writeError(response, ConversationException.validation("childId"));
                            return;
                        }
                        if (NEWLINE.matcher(path.group(2)).find()) {
                            writeError(response, ConversationException.validation("conversationId"));
                            return;
                        }
                    }
                    fallback.handle(request, response, failure);
                });
    }

    /** MVC 오류는 그대로 전달하고 200 본문만 재검사한 뒤 전송한다. */
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        // 길이가 미지정된 chunked 요청도 EOF까지 실제로 비어 있어야 한다.
        if (request.getContentLengthLong() > 0 || request.getInputStream().read() != -1) {
            writeError(response, ConversationException.validation("body"));
            return;
        }

        var cached = new ContentCachingResponseWrapper(response);
        try {
            chain.doFilter(request, cached);
            if (cached.getStatus() == HttpServletResponse.SC_OK) {
                try {
                    verify(request);
                }
                catch (AuthenticationException invalid) {
                    throw new InvalidSessionException();
                }
                catch (AuthStateUnavailableException unavailable) {
                    throw unavailable;
                }
                catch (RuntimeException rejection) {
                    clearSuccess(cached);
                    writeError(cached, rejection);
                }
            }
            cached.copyBodyToResponse();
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

    /** 요청 캐시와 저장 세션이 모두 유효할 때만 별도 트랜잭션으로 연결과 대화 상태를 확인한다. */
    private void verify(HttpServletRequest request) {
        if (!(request.getAttribute(RESPONSE_ACCESS) instanceof ResponseAccess expected)) {
            throw new IllegalStateException("이어하기 응답의 검증 정보가 없습니다.");
        }
        var current = authentication.requireAuthenticatedSession(request);
        var session = request.getSession(false);
        if (!expected.session().equals(current) || session == null) {
            throw new InsufficientAuthenticationException("로그인이 필요합니다.");
        }
        authentication.requireCurrentStoredSession(session.getId(), current);
        resumes.verifyResumeResponse(current, expected.childId(), expected.conversationId(), session.getId());
    }

    /** 실패 시 원본 응답과 캐시에 남은 성공 헤더·본문을 함께 지운다. */
    private void clearSuccess(ContentCachingResponseWrapper cached) {
        ConversationStartResponseFilter.clearSuccess(cached);
        // wrapper가 별도로 기억하는 성공 본문의 길이도 제거한다.
        cached.setHeader("Content-Length", null);
    }

    /** MVC 밖에서 발생한 업무 오류도 기존 처리기의 상태 코드와 오류 형식을 사용한다. */
    private void writeError(HttpServletResponse response, RuntimeException rejection) throws IOException {
        var error = rejection instanceof ChildException child
                ? childErrors.handle(child, response)
                : conversationErrors.handle(rejection instanceof ConversationException conversation
                        ? conversation : new ConversationException(rejection), response);
        response.setStatus(error.getStatusCode().value());
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        json.writeValue(response.getOutputStream(), error.getBody());
    }

    private record ResponseAccess(AuthenticatedSession session, UUID childId, UUID conversationId) { }
}
