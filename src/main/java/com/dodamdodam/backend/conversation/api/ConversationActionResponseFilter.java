package com.dodamdodam.backend.conversation.api;

import com.dodamdodam.backend.auth.session.AuthStateUnavailableException;
import com.dodamdodam.backend.auth.session.AuthenticatedSession;
import com.dodamdodam.backend.auth.session.AuthenticatedSessionService;
import com.dodamdodam.backend.auth.session.SessionCookieRenewalFilter;
import com.dodamdodam.backend.auth.session.SessionCookieRenewalFilter.InvalidSessionException;
import com.dodamdodam.backend.child.api.ChildExceptionHandler;
import com.dodamdodam.backend.child.exception.ChildException;
import com.dodamdodam.backend.conversation.application.ConversationEndService;
import com.dodamdodam.backend.conversation.application.ConversationResumeService;
import com.dodamdodam.backend.conversation.application.TurnAcceptanceService;
import com.dodamdodam.backend.conversation.domain.TurnStatus;
import com.dodamdodam.backend.conversation.dto.EndConversationResult;
import com.dodamdodam.backend.conversation.dto.EndConversationResult.EndPendingReceipt;
import com.dodamdodam.backend.conversation.dto.TurnView;
import com.dodamdodam.backend.conversation.exception.ConversationException;
import com.dodamdodam.backend.conversation.exception.VoiceValidationException;
import com.dodamdodam.backend.conversation.infrastructure.VoiceUploadAdmission;
import com.dodamdodam.backend.global.error.ApiErrorResponses;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.micrometer.observation.ObservationRegistry;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.security.autoconfigure.web.servlet.SecurityFilterProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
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

/** 인증 이후 이어하기·종료·발화 응답을 전송 전까지 보관한다. */
@Component
@NullMarked
public class ConversationActionResponseFilter extends OncePerRequestFilter implements Ordered {

    private static final String BASE_PATH = "/api/v1/children/{childId}/conversations/{conversationId}";
    static final String RESUME_PATH = BASE_PATH + "/resume";
    static final String END_PATH = BASE_PATH + "/end";
    static final String TURN_PATH = BASE_PATH + "/turns";
    private static final RequestMatcher RESUME =
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, RESUME_PATH);
    private static final RequestMatcher END =
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, END_PATH);
    private static final RequestMatcher TURN =
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, TURN_PATH);
    private static final String RESPONSE_ACCESS = ConversationActionResponseFilter.class.getName() + ".access";
    private static final String TURN_ACCESS = ConversationActionResponseFilter.class.getName() + ".turn";
    private static final Pattern RAW_PATH =
            Pattern.compile("/api/v1/children/([^/]+)/conversations/([^/]+)/(?:resume|end|turns)");
    private static final Pattern NEWLINE = Pattern.compile("%0[aAdD]|[\\r\\n]");
    private final int order;
    private final AuthenticatedSessionService authentication;
    private final ConversationResumeService resumes;
    private final ConversationEndService ends;
    private final TurnAcceptanceService turns;
    private final VoiceUploadAdmission uploads;
    private final ChildExceptionHandler childErrors;
    private final ConversationExceptionHandler conversationErrors;
    private final JsonMapper json;

    /** Security가 인증을 마친 경로의 요청·응답을 보호한다. */
    public ConversationActionResponseFilter(SecurityFilterProperties security,
            AuthenticatedSessionService authentication,
            ConversationResumeService resumes, ConversationEndService ends, TurnAcceptanceService turns,
            VoiceUploadAdmission uploads, ChildExceptionHandler childErrors,
            ConversationExceptionHandler conversationErrors, JsonMapper json) {
        this.order = Math.addExact(security.getOrder(), 1);
        this.authentication = authentication;
        this.resumes = resumes;
        this.ends = ends;
        this.turns = turns;
        this.uploads = uploads;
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

    /** 발화 접수 커밋 이후의 결과와 최초 접수 여부를 전송 직전 검증에 사용한다. */
    static void protectTurn(HttpServletRequest request, AuthenticatedSession session, UUID childId, UUID conversationId,
                            UUID clientRequestId, UUID turnId, boolean newlyAccepted) {
        protect(request, session, childId, conversationId);
        request.setAttribute(TURN_ACCESS, new TurnAccess(clientRequestId, turnId, newlyAccepted));
    }

    /** 적용 대상 POST 이외의 요청은 본문을 읽거나 감싸지 않는다. */
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !RESUME.matches(request) && !END.matches(request) && !TURN.matches(request);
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

    /** 발화 POST는 인증 뒤 슬롯을 얻고 MVC가 파트를 읽기 전에 응답 형식을 확정한다. */
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (!TURN.matches(request)) {
            filterResponse(request, response, chain, false);
            return;
        }
        try {
            uploads.acquire();
        }
        catch (VoiceValidationException busy) {
            writeError(response, ApiErrorResponses.internalError(response));
            return;
        }
        try {
            var negotiated = VoiceTurnJsonRequest.negotiate(request);
            if (negotiated == null) {
                response.setStatus(HttpServletResponse.SC_NOT_ACCEPTABLE);
                return;
            }
            filterResponse(negotiated, response, chain, true);
        }
        finally {
            // 지연 multipart 파싱과 DispatcherServlet의 파트 정리까지 같은 슬롯으로 보호한다.
            uploads.release();
        }
    }

    /** MVC 오류는 그대로 전달하고 접수가 끝난 요청만 전송 전에 재검증한다. */
    private void filterResponse(HttpServletRequest request, HttpServletResponse response, FilterChain chain,
                                boolean submitting) throws ServletException, IOException {
        // 이어하기·종료의 빈 본문 검사만 여기에서 수행하고 multipart 원본은 MVC에 전달한다.
        if (!submitting && (request.getContentLengthLong() > 0 || request.getInputStream().read() != -1)) {
            writeError(response, ConversationException.validation("body"));
            return;
        }

        boolean ending = END.matches(request);
        var cached = new ContentCachingResponseWrapper(response);
        try {
            chain.doFilter(request, cached);
            if (cached.getStatus() == HttpServletResponse.SC_OK
                    || ((ending || submitting) && cached.getStatus() == HttpServletResponse.SC_ACCEPTED)) {
                try {
                    if (verifyOrDeferSuccess(request, cached, ending, submitting)) {
                        return;
                    }
                }
                catch (RuntimeException rejection) {
                    rejectSuccess(cached, rejection);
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
            request.removeAttribute(TURN_ACCESS);
        }
    }

    /** 현재 요청의 문맥을 확인하고 발화 응답의 최종 판정과 전송은 쿠키 갱신 뒤로 보류한다. */
    private boolean verifyOrDeferSuccess(HttpServletRequest request, ContentCachingResponseWrapper cached,
                                        boolean ending, boolean submitting) throws IOException {
        if (!(request.getAttribute(RESPONSE_ACCESS) instanceof ResponseAccess expected)) {
            throw new IllegalStateException("대화 응답의 검증 정보가 없습니다.");
        }
        var current = authentication.requireAuthenticatedSession(request);
        var session = request.getSession(false);
        if (!expected.session().equals(current) || session == null) {
            throw new InsufficientAuthenticationException("로그인이 필요합니다.");
        }
        var sessionId = session.getId();
        if (submitting) {
            if (!(request.getAttribute(TURN_ACCESS) instanceof TurnAccess accepted)) {
                throw new IllegalStateException("발화 응답의 검증 정보가 없습니다.");
            }
            if (SessionCookieRenewalFilter.deferUntilRenewed(cached,
                    response -> writeTurnAfterRenewal(response, expected, accepted, sessionId))) {
                return true;
            }
            verifyTurnReceipt(cached, expected, accepted, sessionId);
            return false;
        }
        authentication.requireCurrentStoredSession(sessionId, current);
        if (ending) {
            var latest = ends.currentReceipt(current, expected.childId(), expected.conversationId(), sessionId);
            replaceReceipt(cached, latest);
        } else {
            resumes.verifyResumeResponse(current, expected.childId(), expected.conversationId(), sessionId);
        }
        return false;
    }

    /** 쿠키 갱신이 끝난 응답에 최신 발화 결과를 만들고 업무 Tx가 종료된 뒤 본문을 전송한다. */
    private void writeTurnAfterRenewal(HttpServletResponse response, ResponseAccess expected, TurnAccess accepted,
                                       String sessionId) throws IOException {
        var cached = new ContentCachingResponseWrapper(response);
        try {
            try {
                verifyTurnReceipt(cached, expected, accepted, sessionId);
            }
            catch (RuntimeException rejection) {
                rejectSuccess(cached, rejection);
            }
            cached.copyBodyToResponse();
        }
        catch (IOException | RuntimeException failure) {
            if (!response.isCommitted()) {
                clearSuccess(cached);
            }
            throw failure;
        }
    }

    /** 기존 잠금과 저장 세션 검사 순서로 접근·시간·상태·연결을 재검증한다. */
    private void verifyTurnReceipt(ContentCachingResponseWrapper cached, ResponseAccess expected, TurnAccess accepted,
                                   String sessionId) throws IOException {
        var latest = turns.verifyResponse(expected.session(), sessionId, expected.childId(), expected.conversationId(), accepted.turnId());
        replaceTurnReceipt(cached, expected, accepted, latest);
    }

    /** 거부된 성공 응답을 제거하고 인증 오류는 외곽 필터의 기존 401·503 처리로 넘긴다. */
    private void rejectSuccess(ContentCachingResponseWrapper cached, RuntimeException rejection) throws IOException {
        if (rejection instanceof AuthenticationException) {
            throw new InvalidSessionException();
        }
        if (rejection instanceof AuthStateUnavailableException unavailable) {
            throw unavailable;
        }
        clearSuccess(cached);
        writeError(cached, rejection);
    }

    /** 전송 직전까지 발화가 완료될 수 있어 최신 결과로 상태·재시도 헤더·본문을 함께 교체한다. */
    private void replaceReceipt(ContentCachingResponseWrapper cached, EndConversationResult latest) throws IOException {
        boolean pending = latest instanceof EndPendingReceipt;
        cached.setHeader("Retry-After", pending ? "1" : null);
        replaceBody(cached, pending ? HttpServletResponse.SC_ACCEPTED : HttpServletResponse.SC_OK, latest);
    }

    /** 최초 동기 오류는 기존 오류로, 재전송 terminal은 저장된 발화로 반환한다. */
    private void replaceTurnReceipt(ContentCachingResponseWrapper cached, ResponseAccess target, TurnAccess accepted, TurnView latest)
            throws IOException {
        if (latest.status() == TurnStatus.PROCESSING) {
            var receipt = VoiceTurnController.accepted(target.childId(), target.conversationId(), accepted.clientRequestId(), latest.turnId());
            replaceBody(cached, HttpServletResponse.SC_ACCEPTED, receipt);
            return;
        }
        if (accepted.newlyAccepted() && latest.status() == TurnStatus.FAILED) {
            if ("AI_TIMEOUT".equals(latest.errorCode())) {
                throw ConversationException.aiTimeout();
            }
            if ("AI_UPSTREAM_FAILED".equals(latest.errorCode())) {
                throw ConversationException.aiUpstreamFailed();
            }
        }
        replaceBody(cached, HttpServletResponse.SC_OK, new TerminalTurn(latest, null, List.of()));
    }

    /** 캐시의 응답 본문·길이·상태를 함께 바꾼다. */
    private void replaceBody(ContentCachingResponseWrapper cached, int status, Object data) throws IOException {
        var body = json.writeValueAsBytes(Map.of("data", data));
        cached.resetBuffer();
        cached.setStatus(status);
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
        writeError(response, error);
    }

    /** 기존 오류 정책이 생성한 상태와 본문을 그대로 출력한다. */
    private void writeError(HttpServletResponse response, ResponseEntity<?> error) throws IOException {
        response.setStatus(error.getStatusCode().value());
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        json.writeValue(response.getOutputStream(), error.getBody());
    }

    private record ResponseAccess(AuthenticatedSession session, UUID childId, UUID conversationId) { }
    private record TurnAccess(UUID clientRequestId, UUID turnId, boolean newlyAccepted) { }

    /** 임시 음성 연결 전에도 필수 nullable 필드를 유지한다. */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    private record TerminalTurn(TurnView turn, @Nullable Void audio, List<String> topicSuggestions) {

        /** 허용 발화 내용도 진단 문자열에 포함하지 않는다. */
        @Override
        public String toString() {
            return "TerminalTurn[redacted]";
        }
    }
}
