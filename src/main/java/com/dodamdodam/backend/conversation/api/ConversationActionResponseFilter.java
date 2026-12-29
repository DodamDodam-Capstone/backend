package com.dodamdodam.backend.conversation.api;

import com.dodamdodam.backend.auth.session.AuthStateUnavailableException;
import com.dodamdodam.backend.auth.session.AuthenticatedSession;
import com.dodamdodam.backend.auth.session.AuthenticatedSessionService;
import com.dodamdodam.backend.auth.session.SessionCookieRenewalFilter.InvalidSessionException;
import com.dodamdodam.backend.child.api.ChildExceptionHandler;
import com.dodamdodam.backend.child.exception.ChildException;
import com.dodamdodam.backend.conversation.application.ConversationEndService;
import com.dodamdodam.backend.conversation.application.ConversationResumeService;
import com.dodamdodam.backend.conversation.dto.EndConversationResult;
import com.dodamdodam.backend.conversation.dto.EndConversationResult.EndPendingReceipt;
import com.dodamdodam.backend.conversation.exception.ConversationException;
import io.micrometer.observation.ObservationRegistry;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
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

/** 인증 이후 이어하기·종료 요청의 빈 본문을 확인하고 응답을 전송 전까지 보관한다. */
@Component
@NullMarked
public class ConversationActionResponseFilter extends OncePerRequestFilter implements Ordered {

    private static final String BASE_PATH = "/api/v1/children/{childId}/conversations/{conversationId}";
    static final String RESUME_PATH = BASE_PATH + "/resume";
    static final String END_PATH = BASE_PATH + "/end";
    private static final RequestMatcher RESUME =
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, RESUME_PATH);
    private static final RequestMatcher END =
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, END_PATH);
    private static final String RESPONSE_ACCESS = ConversationActionResponseFilter.class.getName() + ".access";
    private static final Pattern RAW_PATH =
            Pattern.compile("/api/v1/children/([^/]+)/conversations/([^/]+)/(?:resume|end)");
    private static final Pattern NEWLINE = Pattern.compile("%0[aAdD]|[\\r\\n]");
    private final int order;
    private final AuthenticatedSessionService authentication;
    private final ConversationResumeService resumes;
    private final ConversationEndService ends;
    private final ChildExceptionHandler childErrors;
    private final ConversationExceptionHandler conversationErrors;
    private final JsonMapper json;

    /** Security가 인증을 마친 뒤 MVC에 진입하기 직전에 본문을 검사한다. */
    public ConversationActionResponseFilter(SecurityFilterProperties security,
            AuthenticatedSessionService authentication,
            ConversationResumeService resumes, ConversationEndService ends, ChildExceptionHandler childErrors,
            ConversationExceptionHandler conversationErrors, JsonMapper json) {
        this.order = Math.addExact(security.getOrder(), 1);
        this.authentication = authentication;
        this.resumes = resumes;
        this.ends = ends;
        this.childErrors = childErrors;
        this.conversationErrors = conversationErrors;
        this.json = json;
    }

    /** 보안 필터의 설정 순서를 따른다. */
    @Override
    public int getOrder() {
        return order;
    }

    /** 이어하기·종료 트랜잭션이 성공한 경우에만 검증된 식별자를 요청에 남긴다. */
    static void protect(HttpServletRequest request, AuthenticatedSession session, UUID childId, UUID conversationId) {
        request.setAttribute(RESPONSE_ACCESS, new ResponseAccess(session, childId, conversationId));
    }

    /** 이어하기·종료 POST 이외의 요청은 본문을 읽거나 감싸지 않는다. */
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !RESUME.matches(request) && !END.matches(request);
    }

    /** 방화벽이 MVC 전에 거부한 개행만 필드 오류로 표시한다. 다른 거부와 관측은 그대로 유지한다. */
    @Bean
    RequestRejectedHandler conversationActionRequestRejectedHandler(ObjectProvider<ObservationRegistry> registries) {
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

    /** MVC 오류는 그대로 전달하고 이어하기·종료 성공 응답만 전송 전에 재검증한다. */
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        // 길이가 미지정된 chunked 요청도 EOF까지 실제로 비어 있어야 한다.
        if (request.getContentLengthLong() > 0 || request.getInputStream().read() != -1) {
            writeError(response, ConversationException.validation("body"));
            return;
        }

        boolean ending = END.matches(request);
        var cached = new ContentCachingResponseWrapper(response);
        try {
            chain.doFilter(request, cached);
            if (cached.getStatus() == HttpServletResponse.SC_OK
                    || (ending && cached.getStatus() == HttpServletResponse.SC_ACCEPTED)) {
                try {
                    verifySuccess(request, cached, ending);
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
    private void verifySuccess(HttpServletRequest request, ContentCachingResponseWrapper cached, boolean ending)
            throws IOException {
        if (!(request.getAttribute(RESPONSE_ACCESS) instanceof ResponseAccess expected)) {
            throw new IllegalStateException("대화 응답의 검증 정보가 없습니다.");
        }
        var current = authentication.requireAuthenticatedSession(request);
        var session = request.getSession(false);
        if (!expected.session().equals(current) || session == null) {
            throw new InsufficientAuthenticationException("로그인이 필요합니다.");
        }
        var sessionId = session.getId();
        authentication.requireCurrentStoredSession(sessionId, current);
        if (ending) {
            var latest = ends.currentReceipt(current, expected.childId(), expected.conversationId(), sessionId);
            replaceReceipt(cached, latest);
        } else {
            resumes.verifyResumeResponse(current, expected.childId(), expected.conversationId(), sessionId);
        }
    }

    /** 전송 직전까지 발화가 완료될 수 있어 최신 결과로 상태·재시도 헤더·본문을 함께 교체한다. */
    private void replaceReceipt(ContentCachingResponseWrapper cached, EndConversationResult latest) throws IOException {
        var body = json.writeValueAsBytes(Map.of("data", latest));
        boolean pending = latest instanceof EndPendingReceipt;
        cached.resetBuffer();
        cached.setStatus(pending ? HttpServletResponse.SC_ACCEPTED : HttpServletResponse.SC_OK);
        cached.setHeader("Retry-After", pending ? "1" : null);
        cached.setCharacterEncoding(StandardCharsets.UTF_8.name());
        cached.setContentType(MediaType.APPLICATION_JSON_VALUE);
        cached.setContentLength(body.length);
        cached.getOutputStream().write(body);
    }

    /** 실패 시 원본 응답과 캐시에 남은 성공 헤더·본문을 함께 지운다. */
    private void clearSuccess(ContentCachingResponseWrapper cached) {
        ConversationStartResponseFilter.clearSuccess(cached);
        // wrapper가 별도로 기억하는 성공 본문의 길이도 제거한다.
        cached.setHeader("Content-Length", null);
        cached.setHeader("Retry-After", null);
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
