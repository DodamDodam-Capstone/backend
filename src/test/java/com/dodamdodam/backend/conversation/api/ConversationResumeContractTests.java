package com.dodamdodam.backend.conversation.api;

import com.dodamdodam.backend.TestcontainersConfiguration;
import com.dodamdodam.backend.auth.session.AuthenticatedSession;
import com.dodamdodam.backend.auth.session.AuthenticatedSessionService;
import com.dodamdodam.backend.auth.session.SessionSecurityRepository;
import com.dodamdodam.backend.conversation.application.ConversationClosureCoordinator;
import com.dodamdodam.backend.conversation.application.ConversationService;
import com.dodamdodam.backend.conversation.dto.StartConversationRequest;
import com.dodamdodam.backend.conversation.infrastructure.ConversationRepository;
import com.jayway.jsonpath.JsonPath;
import jakarta.servlet.http.Cookie;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockCookie;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.session.Session;
import org.springframework.session.jdbc.JdbcIndexedSessionRepository;
import org.springframework.session.web.http.CookieSerializer;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.handler;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@Import({TestcontainersConfiguration.class, ConversationCreationContractTests.ResponseGate.class})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.session.jdbc.cleanup-cron=-")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ConversationResumeContractTests {

    private static final String PATH = "/api/v1/children/{childId}/conversations/{conversationId}/resume";
    private static final OffsetDateTime NOW = OffsetDateTime.parse("2026-10-03T09:00:00.123456+09:00");

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @MockitoSpyBean private JdbcIndexedSessionRepository sessions;
    @Autowired private ConversationClosureCoordinator closure;
    @Autowired private ConversationCreationContractTests.ResponseGate responseGate;
    @Autowired @Qualifier("cookieSerializer") private CookieSerializer cookies;
    @Autowired private SessionSecurityRepository security;
    @Autowired private ConversationService creation;
    @MockitoSpyBean private ConversationRepository repository;
    @LocalServerPort private int port;

    private final UUID accountId = UUID.randomUUID();
    private UUID childId;
    private UUID conversationId;
    private AuthenticatedSession login;
    private Cookie session;
    private Cookie csrf;
    private String token;

    @BeforeEach
    void prepare() throws Exception {
        doReturn(NOW).when(repository).currentTime();
        childId = createChild(accountId);
        // 시작한 문맥과 다른 로그인에서 PIN이나 시작 키 없이 이어하기를 요청한다.
        var original = security.createLoginContext(accountId, null);
        conversationId = creation.create(original, childId, new StartConversationRequest(UUID.randomUUID()))
                .result().conversationId();
        login = security.createLoginContext(accountId, null);
        session = browserSession(login);
        var response = mockMvc.perform(get("/api/v1/auth/csrf").cookie(session))
                .andExpect(status().isOk()).andReturn().getResponse();
        csrf = Objects.requireNonNull(response.getCookie("XSRF-TOKEN"));
        token = JsonPath.read(response.getContentAsString(), "$.token");
    }

    @Test
    void resumesWithNoBodyAndNoPin() throws Exception {
        for (int attempt = 1; attempt <= 2; attempt++) {
            var response = mockMvc.perform(resume()).andExpect(status().isOk()).andReturn().getResponse();
            Map<String, Object> envelope = JsonPath.read(response.getContentAsString(), "$");
            Map<String, Object> data = JsonPath.read(response.getContentAsString(), "$.data");
            assertThat(envelope).containsOnlyKeys("data");
            assertThat(data).containsOnlyKeys("conversationId", "status", "startedAt", "turns",
                            "processingTurnId", "serviceDate", "scheduledEndAt")
                    .containsEntry("conversationId", conversationId.toString()).containsEntry("status", "ACTIVE")
                    .containsEntry("startedAt", "2026-10-03T09:00:00+09:00")
                    .containsEntry("turns", List.of()).containsEntry("processingTurnId", null)
                    .containsEntry("serviceDate", "2026-10-03")
                    .containsEntry("scheduledEndAt", "2026-10-04T00:00:00+09:00");
            assertThat(response.getHeader("Location")).isNull();
            assertThat(response.getHeader("Cache-Control")).contains("no-store");
            assertThat(response.getHeader("X-Request-ID")).isNotBlank();
            assertThat(linkCount()).isEqualTo(2);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {" ", "{}", "null"})
    void rejectsEvenOneBodyByte(String body) throws Exception {
        error(resume().contentType("application/json").content(body), 400, "VALIDATION_FAILED", "body");
    }

    @Test
    void rejectsChunkedBodyWithoutContentLength() throws Exception {
        // MockMvc가 본문 길이를 계산하므로 길이 미상 요청은 실제 HTTP/1.1로 전송한다.
        var body = HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(new byte[] {32}));
        assertThat(body.contentLength()).isNegative();
        var uri = URI.create("http://localhost:" + port + "/api/v1/children/" + childId
                + "/conversations/" + conversationId + "/resume");
        var call = HttpRequest.newBuilder(uri).version(HttpClient.Version.HTTP_1_1)
                .timeout(Duration.ofSeconds(10)).header("X-XSRF-TOKEN", token)
                .header("Cookie", "JSESSIONID=" + session.getValue() + "; XSRF-TOKEN=" + csrf.getValue())
                .POST(body).build();
        try (var client = HttpClient.newHttpClient()) {
            var response = client.send(call, HttpResponse.BodyHandlers.ofString());
            assertThat(linkCount()).isOne();
            assertThat(response.statusCode()).isEqualTo(400);
            assertErrorBody(response.body(), response.headers().firstValue("X-Request-ID").orElseThrow(),
                    "VALIDATION_FAILED", "body");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"1-1-1-1-1", "not-a-uuid", "11111111-1111-4111-8111-111111111111\n"})
    void rejectsMalformedChildId(String value) throws Exception {
        error(request(value, conversationId), 400, "VALIDATION_FAILED", "childId");
    }

    @ParameterizedTest
    @ValueSource(strings = {"1-1-1-1-1", "not-a-uuid", "11111111-1111-4111-8111-111111111111\n"})
    void rejectsMalformedConversationId(String value) throws Exception {
        error(request(childId, value), 400, "VALIDATION_FAILED", "conversationId");
    }

    @Test
    void keepsDefaultFirewallRejectionOutsideResume() throws Exception {
        // 시작 API의 개행 경로는 기존 방화벽 응답 그대로 유지한다.
        var response = mockMvc.perform(post("/api/v1/children/{id}/conversations", childId + "\n"))
                .andExpect(status().isBadRequest()).andReturn().getResponse();
        assertThat(response.getContentAsByteArray()).isEmpty();
        assertThat(linkCount()).isOne();
    }

    @Test
    void missingCsrfPrecedesLoginAndBodyValidation() throws Exception {
        error(post(PATH, childId, conversationId).content(" "), 403, "CSRF_INVALID");
    }

    @Test
    void mismatchedCsrfRejectsLoggedInRequest() throws Exception {
        error(post(PATH, childId, conversationId).cookie(session, csrf).header("X-XSRF-TOKEN", token + "x"),
                403, "CSRF_INVALID");
    }

    @Test
    void enforcesAuthBeforeValidation() throws Exception {
        error(post(PATH, "bad", "bad").cookie(csrf).header("X-XSRF-TOKEN", token).content("{}"),
                401, "AUTHENTICATION_REQUIRED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"REVOKED", "EXPIRED"})
    void invalidLoginCannotResume(String change) throws Exception {
        if ("REVOKED".equals(change)) {
            assertThat(security.revokeCurrentContext(accountId, login.securityContextId())).isTrue();
        } else {
            jdbc.update("""
                    UPDATE session_security SET created_at = clock_timestamp() - INTERVAL '2 minutes',
                        expires_at = clock_timestamp() - INTERVAL '1 second' WHERE id = ?
                    """, login.securityContextId());
        }
        error(resume(), 401, "AUTHENTICATION_REQUIRED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"FOREIGN", "MISMATCH", "UNKNOWN_CHILD", "UNKNOWN_CONVERSATION"})
    void hidesForeignConversation(String kind) throws Exception {
        var otherAccount = UUID.randomUUID();
        var otherChild = createChild(otherAccount);
        var otherLogin = security.createLoginContext(otherAccount, null);
        var otherId = creation.create(otherLogin, otherChild, new StartConversationRequest(UUID.randomUUID()))
                .result().conversationId();
        var call = switch (kind) {
            case "FOREIGN" -> post(PATH, childId, conversationId)
                    .cookie(browserSession(otherLogin), csrf)
                    .header("X-XSRF-TOKEN", token);
            case "MISMATCH" -> request(childId, otherId);
            case "UNKNOWN_CHILD" -> request(UUID.randomUUID(), conversationId);
            case "UNKNOWN_CONVERSATION" -> request(childId, UUID.randomUUID());
            default -> throw new AssertionError(kind);
        };
        // 컨트롤러 매핑 누락으로 반환된 404가 소유권 검사를 통과하지 않도록 한다.
        var response = mockMvc.perform(call).andExpect(handler().handlerType(ConversationController.class))
                .andReturn().getResponse();
        assertError(response, 404, "RESOURCE_NOT_FOUND");
        assertThat(response.getContentAsString()).doesNotContain(conversationId.toString(), otherId.toString(), "ACTIVE");
    }

    @Test
    void rejectsOutsideServiceHours() throws Exception {
        doReturn(NOW.withHour(7)).when(repository).currentTime();
        error(resume(), 403, "SERVICE_HOURS_CLOSED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"CLOSING", "ENDED"})
    void rejectsClosingAndEnded(String state) throws Exception {
        if ("CLOSING".equals(state)) {
            jdbc.update("""
                    INSERT INTO conversation_turns (id, conversation_id, client_request_id, request_hash, sequence,
                        status, child_text_visibility, reply_text_visibility, created_at, processing_deadline_at)
                    VALUES (?, ?, ?, ?, 1, 'PROCESSING', 'OMITTED', 'OMITTED', ?, ?)
                    """, UUID.randomUUID(), conversationId, UUID.randomUUID(), "a".repeat(64), NOW, NOW.plusSeconds(30));
        }
        doReturn(NOW.plusSeconds(1)).when(repository).currentTime();
        var closed = closure.reconcile(accountId, childId, conversationId, ConversationClosureCoordinator.Trigger.REQUEST_END);
        assertThat(closed.state().status()).isEqualTo(state);
        error(resume(), 409, "CONVERSATION_" + state);
    }

    @Test
    void rateLimitPrecedesCsrfAndIncludesRetryAfter() throws Exception {
        jdbc.update("""
                UPDATE auth_rate_limits SET attempt_count = 300, window_started_at = clock_timestamp(),
                    expires_at = clock_timestamp() + INTERVAL '60 seconds', blocked_until = NULL WHERE action = 'API_IP'
                """);
        try {
            var response = error(post(PATH, childId, conversationId), 429, "RATE_LIMITED");
            assertThat(Long.parseLong(response.getHeader("Retry-After"))).isPositive();
        } finally {
            jdbc.update("DELETE FROM auth_rate_limits WHERE action = 'API_IP'");
        }
    }

    @Test
    void unavailableSessionStoreDoesNotExposeData() throws Exception {
        doThrow(new DataAccessResourceFailureException("test")).when(sessions).findById(anyString());
        error(resume(), 503, "AUTH_STATE_UNAVAILABLE");
    }

    @Test
    @Timeout(25)
    void rejectsLinkLossBeforeSendingWithoutRebinding() throws Exception {
        var call = resume();
        var pause = responseGate.pauseNext();
        try (var worker = Executors.newSingleThreadExecutor()) {
            var pending = worker.submit(() -> mockMvc.perform(call).andReturn().getResponse());
            try {
                assertThat(pause.ready.await(10, TimeUnit.SECONDS)).as("이어하기 성공 응답 생성").isTrue();
                assertThat(jdbc.update("""
                        DELETE FROM conversation_session_links WHERE conversation_id = ? AND session_security_id = ?
                        """, conversationId, login.securityContextId())).isOne();
            } finally {
                pause.resume.countDown();
            }
            assertError(pending.get(10, TimeUnit.SECONDS), 403, "CHILD_SESSION_REQUIRED");
        } finally {
            responseGate.reset();
        }
    }

    private MockHttpServletResponse error(MockHttpServletRequestBuilder call, int status, String code,
                                          String... fields) throws Exception {
        var response = mockMvc.perform(call).andReturn().getResponse();
        assertError(response, status, code, fields);
        return response;
    }

    private void assertError(MockHttpServletResponse response, int status, String code, String... fields) throws Exception {
        assertThat(linkCount()).isOne();
        assertThat(response.getStatus()).isEqualTo(status);
        assertErrorBody(response.getContentAsString(), response.getHeader("X-Request-ID"), code, fields);
        assertThat(response.getHeader("Cache-Control")).contains("no-store");
        assertThat(response.getHeader("Location")).isNull();
    }

    private void assertErrorBody(String json, String requestId, String code, String... fields) {
        assertThat(json).as("공통 오류 JSON 본문 (%s)", code).isNotBlank();
        Map<String, Object> envelope = JsonPath.read(json, "$");
        Map<String, Object> error = JsonPath.read(json, "$.error");
        List<Map<String, Object>> details = JsonPath.read(json, "$.error.fields");
        assertThat(envelope).containsOnlyKeys("error");
        assertThat(requestId).isNotBlank();
        assertThat(error).containsOnlyKeys("code", "message", "requestId", "fields")
                .containsEntry("code", code).containsEntry("requestId", requestId);
        assertThat(details).extracting(detail -> detail.get("field")).containsExactlyElementsOf(List.of(fields));
    }

    private MockHttpServletRequestBuilder resume() {
        return request(childId, conversationId);
    }

    private MockHttpServletRequestBuilder request(Object child, Object conversation) {
        return post(PATH, child, conversation).cookie(session, csrf).header("X-XSRF-TOKEN", token);
    }

    private int linkCount() {
        return jdbc.queryForObject("""
                SELECT count(*) FROM conversation_session_links WHERE conversation_id = ? OR session_security_id = ?
                """, Integer.class, conversationId, login.securityContextId());
    }

    private UUID createChild(UUID owner) {
        var id = UUID.randomUUID();
        jdbc.update("INSERT INTO accounts (id, email) VALUES (?, ?)", owner, owner + "@example.invalid");
        jdbc.update("""
                INSERT INTO children (id, account_id, name, nickname, birth_date, gender, character_id)
                VALUES (?, ?, '가나', '별이', DATE '2020-05-12', 'FEMALE', 'dodam-girl')
                """, id, owner);
        return id;
    }

    private Cookie browserSession(AuthenticatedSession current) {
        Session stored = sessions.createSession();
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(current.accountId().toString(),
                null, List.of(new SimpleGrantedAuthority("ROLE_USER"))));
        stored.setAttribute(AuthenticatedSessionService.ACCOUNT_ID, current.accountId());
        stored.setAttribute(AuthenticatedSessionService.SECURITY_CONTEXT_ID, current.securityContextId());
        stored.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY, context);
        var response = new MockHttpServletResponse();
        cookies.writeCookieValue(new CookieSerializer.CookieValue(new MockHttpServletRequest(), response, stored.getId()));
        return MockCookie.parse(Objects.requireNonNull(response.getHeader("Set-Cookie")));
    }
}
