package com.dodamdodam.backend.conversation.api;

import com.dodamdodam.backend.auth.application.EmailVerificationIssuanceService;
import com.dodamdodam.backend.auth.application.EmailVerificationService;
import com.dodamdodam.backend.auth.session.AuthStateErrorFilter;
import com.dodamdodam.backend.auth.session.AuthStateErrorHandler;
import com.dodamdodam.backend.auth.session.AuthStateUnavailableException;
import com.dodamdodam.backend.auth.session.AuthenticatedSession;
import com.dodamdodam.backend.auth.session.AuthenticatedSessionService;
import com.dodamdodam.backend.auth.session.SessionLifecycleService;
import com.dodamdodam.backend.child.api.ChildExceptionHandler;
import com.dodamdodam.backend.conversation.application.ConversationEndService;
import com.dodamdodam.backend.conversation.application.ConversationResumeService;
import com.dodamdodam.backend.conversation.application.TurnAcceptanceService;
import com.dodamdodam.backend.conversation.infrastructure.VoiceUploadAdmission;
import com.dodamdodam.backend.conversation.domain.ConversationStatus;
import com.dodamdodam.backend.conversation.domain.SummaryStatus;
import com.dodamdodam.backend.conversation.dto.EndConversationResult;
import com.dodamdodam.backend.conversation.dto.EndConversationResult.EndPendingReceipt;
import com.dodamdodam.backend.conversation.dto.EndConversationResult.EndReceipt;
import com.dodamdodam.backend.conversation.exception.ConversationException;
import com.dodamdodam.backend.guardian.application.GuardianAccessService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.security.autoconfigure.web.servlet.SecurityFilterProperties;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.InsufficientAuthenticationException;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 종료 접수와 실제 전송 사이에 결과나 권한이 바뀌는 상황을 검증한다. */
class ConversationEndResponseFilterTests {

    private static final UUID CHILD = UUID.randomUUID();
    private static final UUID CONVERSATION = UUID.randomUUID();
    private static final String PATH = "/api/v1/children/" + CHILD + "/conversations/" + CONVERSATION + "/end";
    private static final AuthenticatedSession SESSION = new AuthenticatedSession(UUID.randomUUID(), UUID.randomUUID());
    private static final EndPendingReceipt PENDING = new EndPendingReceipt(CONVERSATION, ConversationStatus.CLOSING);
    private static final OffsetDateTime ENDED_AT = OffsetDateTime.parse("2026-12-20T12:34:56+09:00");
    private static final EndReceipt FINAL = new EndReceipt(CONVERSATION, ConversationStatus.ENDED,
            ENDED_AT, SummaryStatus.READY);

    private final AuthenticatedSessionService authentication = mock(AuthenticatedSessionService.class);
    private final ConversationResumeService resumes = mock(ConversationResumeService.class);
    private final ConversationEndService ends = mock(ConversationEndService.class);
    private final JsonMapper json = JsonMapper.builder().build();
    private final ConversationActionResponseFilter filter = new ConversationActionResponseFilter(
            new SecurityFilterProperties(), authentication, resumes, ends,
            mock(TurnAcceptanceService.class), mock(VoiceUploadAdmission.class),
            new ChildExceptionHandler(), new ConversationExceptionHandler(), json);
    private final MockHttpServletRequest request = new MockHttpServletRequest("POST", PATH);
    private final MockHttpServletResponse response = new MockHttpServletResponse() {
        // 원본에 성공 본문을 먼저 썼다가 오류 처리 중 지우는 경우도 누출로 본다.
        @Override
        public void resetBuffer() {
            assertThat(getContentAsByteArray()).isEmpty();
            super.resetBuffer();
        }

        @Override
        public void reset() {
            assertThat(getContentAsByteArray()).isEmpty();
            super.reset();
        }
    };

    @BeforeEach
    void prepare() {
        request.setSession(new MockHttpSession(null, "current"));
        request.setRequestedSessionId("stale");
        response.setHeader("X-Request-ID", "request-id");
        response.setHeader("Cache-Control", "no-store");
        when(authentication.requireAuthenticatedSession(request)).thenReturn(SESSION);
    }

    @ParameterizedTest
    @ValueSource(ints = {200, 202})
    void protectsBothSuccessStatuses(int status) throws Exception {
        EndConversationResult latest = status == 202 ? PENDING : FINAL;
        when(ends.currentReceipt(SESSION, CHILD, CONVERSATION, "current")).thenReturn(latest);

        filter.doFilter(request, response, success(status, true));

        assertReceipt(status, latest);
        var order = inOrder(authentication, ends);
        order.verify(authentication).requireAuthenticatedSession(request);
        order.verify(authentication).requireCurrentStoredSession("current", SESSION);
        order.verify(ends).currentReceipt(SESSION, CHILD, CONVERSATION, "current");
        verifyNoInteractions(resumes);
    }

    @Test
    void upgradesStalePendingToFinal() throws Exception {
        when(ends.currentReceipt(SESSION, CHILD, CONVERSATION, "current")).thenReturn(FINAL);
        response.setHeader("Retry-After", "1");

        filter.doFilter(request, response, success(202, true));

        assertReceipt(200, FINAL);
    }

    @ParameterizedTest
    @CsvSource({
            "200, UNMARKED, 500, INTERNAL_ERROR",
            "202, UNMARKED, 500, INTERNAL_ERROR",
            "202, REPLACED, 401, AUTHENTICATION_REQUIRED",
            "202, MISSING, 401, AUTHENTICATION_REQUIRED",
            "202, EXPIRED, 401, AUTHENTICATION_REQUIRED",
            "202, STORE_FAILED, 503, AUTH_STATE_UNAVAILABLE",
            "202, LINK, 403, CHILD_SESSION_REQUIRED",
            "200, LINK, 403, CHILD_SESSION_REQUIRED"
    })
    void rejectsMissingMarkerAndChangedSession(int original, String cause, int status, String code) throws Exception {
        switch (cause) {
            case "UNMARKED" -> { }
            case "REPLACED" -> when(authentication.requireAuthenticatedSession(request))
                    .thenReturn(new AuthenticatedSession(SESSION.accountId(), UUID.randomUUID()));
            case "MISSING" -> request.setSession(null);
            case "EXPIRED" -> when(authentication.requireCurrentStoredSession("current", SESSION))
                    .thenThrow(new InsufficientAuthenticationException("로그인이 필요합니다."));
            case "STORE_FAILED" -> when(authentication.requireCurrentStoredSession("current", SESSION))
                    .thenThrow(new AuthStateUnavailableException());
            case "LINK" -> when(ends.currentReceipt(SESSION, CHILD, CONVERSATION, "current"))
                    .thenThrow(ConversationException.childSessionRequired());
            default -> throw new AssertionError(cause);
        }
        var outer = new AuthStateErrorFilter(new AuthStateErrorHandler(json), mock(SessionLifecycleService.class),
                mock(GuardianAccessService.class), json, mock(EmailVerificationIssuanceService.class),
                mock(EmailVerificationService.class));
        response.setHeader("Location", "/old");
        if (original == 202) {
            response.setHeader("Retry-After", "1");
        }

        outer.doFilter(request, response,
                (req, res) -> filter.doFilter(req, res, success(original, !cause.equals("UNMARKED"))));

        assertThat(response.getStatus()).isEqualTo(status);
        var body = json.readTree(response.getContentAsByteArray());
        assertThat(body.propertyNames()).containsExactly("error");
        assertThat(body.at("/error/code").asString()).isEqualTo(code);
        assertThat(response.getContentAsString()).doesNotContain(CONVERSATION.toString(), "CLOSING", "ENDED");
        assertThat(response.getHeader("Location")).isNull();
        assertThat(response.getHeader("Retry-After")).isNull();
        assertThat(response.getHeaders("Set-Cookie")).containsExactly("XSRF-TOKEN=keep");
        assertThat(response.getHeader("X-Request-ID")).isEqualTo("request-id");
        assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
        if (response.containsHeader("Content-Length")) {
            assertThat(response.getContentLength()).isEqualTo(response.getContentAsByteArray().length);
        }
        verifyNoInteractions(resumes);
        if (!cause.equals("LINK")) {
            verifyNoInteractions(ends);
        }
    }

    @Test
    void preservesRateLimitAndOtherRoutes() throws Exception {
        var other = new MockHttpServletRequest("POST", PATH + "/extra");
        other.setContent(new byte[] {1});
        filter.doFilter(other, response, (req, res) -> assertThat(res).isSameAs(response));

        String error = "{\"error\":{\"code\":\"RATE_LIMITED\"}}";
        filter.doFilter(request, response, (req, res) -> {
            var http = (HttpServletResponse) res;
            http.setStatus(429);
            http.setHeader("Retry-After", "37");
            http.getWriter().write(error);
        });

        assertThat(response.getStatus()).isEqualTo(429);
        assertThat(response.getHeaders("Retry-After")).containsExactly("37");
        assertThat(response.getContentAsString()).isEqualTo(error);
        verifyNoInteractions(authentication, resumes, ends);
    }

    private FilterChain success(int status, boolean marked) {
        return (req, res) -> {
            if (marked) {
                ConversationActionResponseFilter.protect(request, SESSION, CHILD, CONVERSATION);
            }
            var http = (HttpServletResponse) res;
            http.setStatus(status);
            http.setContentType("application/json");
            http.addHeader("Set-Cookie", "JSESSIONID=renewed");
            http.addHeader("Set-Cookie", "XSRF-TOKEN=keep");
            // 200이 유지돼도 요약 상태는 전송 직전에 달라질 수 있다.
            EndConversationResult original = status == 202 ? PENDING
                    : new EndReceipt(CONVERSATION, ConversationStatus.ENDED, ENDED_AT, SummaryStatus.PENDING);
            byte[] bytes = json.writeValueAsBytes(Map.of("data", original));
            http.setContentLength(bytes.length);
            http.getOutputStream().write(bytes);
            http.flushBuffer();
            assertThat(response.getContentAsByteArray()).isEmpty();
            assertThat(response.isCommitted()).isFalse();
        };
    }

    private void assertReceipt(int status, EndConversationResult latest) {
        assertThat(response.getStatus()).isEqualTo(status);
        assertThat(new String(response.getContentAsByteArray(), StandardCharsets.UTF_8))
                .isEqualTo(json.writeValueAsString(Map.of("data", latest)));
        assertThat(response.getContentLength()).isEqualTo(response.getContentAsByteArray().length);
        if (status == 202) {
            assertThat(response.getHeaders("Retry-After")).containsExactly("1");
        } else {
            assertThat(response.getHeader("Retry-After")).isNull();
        }
    }
}
