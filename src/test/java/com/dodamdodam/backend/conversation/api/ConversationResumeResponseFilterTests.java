package com.dodamdodam.backend.conversation.api;

import com.dodamdodam.backend.auth.session.AuthStateUnavailableException;
import com.dodamdodam.backend.auth.session.AuthenticatedSession;
import com.dodamdodam.backend.auth.session.AuthenticatedSessionService;
import com.dodamdodam.backend.auth.session.SessionCookieRenewalFilter.InvalidSessionException;
import com.dodamdodam.backend.child.api.ChildExceptionHandler;
import com.dodamdodam.backend.child.exception.ChildException;
import com.dodamdodam.backend.conversation.application.ConversationEndService;
import com.dodamdodam.backend.conversation.application.ConversationResumeService;
import com.dodamdodam.backend.conversation.application.TurnAcceptanceService;
import com.dodamdodam.backend.conversation.infrastructure.VoiceUploadAdmission;
import com.dodamdodam.backend.conversation.exception.ConversationException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.security.autoconfigure.web.servlet.SecurityFilterProperties;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ConversationResumeResponseFilterTests {

    private static final UUID CHILD = UUID.randomUUID();
    private static final UUID CONVERSATION = UUID.randomUUID();
    private static final String PATH = "/api/v1/children/" + CHILD + "/conversations/" + CONVERSATION + "/resume";
    private static final AuthenticatedSession SESSION = new AuthenticatedSession(UUID.randomUUID(), UUID.randomUUID());
    private final AuthenticatedSessionService authentication = mock(AuthenticatedSessionService.class);
    private final ConversationResumeService resumes = mock(ConversationResumeService.class);
    private final ConversationEndService ends = mock(ConversationEndService.class);
    private final MockHttpServletRequest request = new MockHttpServletRequest("POST", PATH);
    private final MockHttpServletResponse response = new MockHttpServletResponse();
    private final JsonMapper json = JsonMapper.builder().build();
    private ConversationActionResponseFilter filter;

    @BeforeEach
    void prepare() {
        var security = new SecurityFilterProperties();
        security.setOrder(-170);
        filter = new ConversationActionResponseFilter(security, authentication, resumes, ends,
                mock(TurnAcceptanceService.class), mock(VoiceUploadAdmission.class),
                new ChildExceptionHandler(), new ConversationExceptionHandler(), json);
        request.setSession(new MockHttpSession(null, "current"));
        response.setHeader("X-Request-ID", "request-id");
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("Access-Control-Allow-Origin", "https://example.invalid");
        when(authentication.requireAuthenticatedSession(request)).thenReturn(SESSION);
    }

    @ParameterizedTest
    @ValueSource(longs = {-1, 0, 1})
    void rejectsNonEmptyBeforeMvc(long length) throws Exception {
        // 길이가 없거나 0이라고 해도 실제 입력에 한 바이트가 있으면 거부한다.
        var body = new MockHttpServletRequest("POST", PATH) {
            @Override
            public long getContentLengthLong() {
                return length;
            }
        };
        body.setContent(length > 0 ? new byte[0] : new byte[] {0});
        filter.doFilter(body, response, (req, res) -> fail("MVC 진입"));

        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(json.readTree(response.getContentAsByteArray()).at("/error/fields/0/field").asString())
                .isEqualTo("body");
        verifyNoInteractions(authentication, resumes, ends);
    }

    @Test
    void verifiesCurrentSessionAndLinkBeforeReleasingBytes() throws Exception {
        assertThat(filter.getOrder()).isEqualTo(-169);
        request.setRequestedSessionId("stale");
        filter.doFilter(request, response, success());
        var order = inOrder(authentication, resumes);
        order.verify(authentication).requireAuthenticatedSession(request);
        order.verify(authentication).requireCurrentStoredSession("current", SESSION);
        order.verify(resumes).verifyResumeResponse(SESSION, CHILD, CONVERSATION, "current");
        verifyNoInteractions(ends);
        assertThat(response.getContentAsString()).isEqualTo("private");
    }

    @ParameterizedTest
    @ValueSource(strings = {"LINK", "CHILD"})
    void clearsDelayedSuccess(String cause) throws Exception {
        boolean link = cause.equals("LINK");
        doThrow(link ? ConversationException.childSessionRequired() : ChildException.notFound())
                .when(resumes).verifyResumeResponse(SESSION, CHILD, CONVERSATION, "current");
        filter.doFilter(request, response, success());

        assertThat(response.getStatus()).isEqualTo(link ? 403 : 404);
        assertThat(response.getContentAsString()).contains(link ? "CHILD_SESSION_REQUIRED" : "RESOURCE_NOT_FOUND")
                .doesNotContain("private");
        assertThat(response.getContentLength()).isEqualTo(response.getContentAsByteArray().length);
        assertHeaders();
    }

    @ParameterizedTest
    @ValueSource(strings = {"REPLACED", "MISSING", "STORE_FAILED"})
    void propagatesAuthenticationFailureWithoutWritingSuccess(String failure) {
        switch (failure) {
            case "REPLACED" -> when(authentication.requireAuthenticatedSession(request))
                    .thenReturn(new AuthenticatedSession(SESSION.accountId(), UUID.randomUUID()));
            case "MISSING" -> request.setSession(null);
            default -> doThrow(new AuthStateUnavailableException())
                    .when(authentication).requireCurrentStoredSession("current", SESSION);
        }
        assertThatThrownBy(() -> filter.doFilter(request, response, success()))
                .isInstanceOf(failure.equals("STORE_FAILED") ? AuthStateUnavailableException.class : InvalidSessionException.class);
        assertThat(response.getContentAsByteArray()).isEmpty();
        assertThat(response.getHeader("Content-Length")).isNull();
        assertHeaders();
        verifyNoInteractions(resumes, ends);
    }

    @Test
    void skipsOtherPathsAndPreservesErrors() throws Exception {
        var end = PATH.replace("/resume", "/end");
        for (var other : new MockHttpServletRequest[] {new MockHttpServletRequest("GET", PATH),
                new MockHttpServletRequest("POST", PATH + "/extra"), new MockHttpServletRequest("GET", end),
                new MockHttpServletRequest("POST", end + "/extra")}) {
            other.setContent(new byte[] {1});
            filter.doFilter(other, response, (req, res) -> assertThat(res).isSameAs(response));
        }
        filter.doFilter(request, response, (req, res) -> {
            ConversationActionResponseFilter.protect(request, SESSION, CHILD, CONVERSATION);
            ((HttpServletResponse) res).setStatus(409);
            res.getWriter().write("existing error");
        });
        assertThat(response.getStatus()).isEqualTo(409);
        assertThat(response.getContentAsString()).isEqualTo("existing error");
        verifyNoInteractions(authentication, resumes, ends);
    }

    @Test
    void discardsPartialBodyWhenMvcFails() {
        var failure = new IOException("전송 중단");
        assertThatThrownBy(() -> filter.doFilter(request, response, (req, res) -> {
            success().doFilter(req, res);
            throw failure;
        })).isSameAs(failure);
        assertThat(response.getContentAsByteArray()).isEmpty();
        assertThat(response.getHeader("Content-Length")).isNull();
        assertHeaders();
        verifyNoInteractions(authentication, resumes, ends);
    }

    @Test
    void neverReleasesUnmarkedSuccess() throws Exception {
        filter.doFilter(request, response, (req, res) -> res.getWriter().write("private"));
        assertThat(response.getStatus()).isEqualTo(500);
        assertThat(response.getContentAsString()).contains("INTERNAL_ERROR").doesNotContain("private");
        verifyNoInteractions(authentication, resumes, ends);
    }

    private FilterChain success() {
        return (req, res) -> {
            ConversationActionResponseFilter.protect(request, SESSION, CHILD, CONVERSATION);
            var http = (HttpServletResponse) res;
            http.setHeader("Location", "/old");
            http.setContentLength(7);
            http.addHeader("Set-Cookie", "JSESSIONID=renewed");
            http.addHeader("Set-Cookie", "XSRF-TOKEN=keep");
            http.getWriter().write("private");
            http.flushBuffer();
            assertThat(response.getContentAsByteArray()).isEmpty();
            assertThat(response.isCommitted()).isFalse();
        };
    }

    private void assertHeaders() {
        assertThat(response.getHeader("Location")).isNull();
        assertThat(response.getHeaders("Set-Cookie")).containsExactly("XSRF-TOKEN=keep");
        assertThat(response.getHeader("X-Request-ID")).isEqualTo("request-id");
        assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
        assertThat(response.getHeader("Access-Control-Allow-Origin")).isEqualTo("https://example.invalid");
    }
}
