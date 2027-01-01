package com.dodamdodam.backend.conversation.api;

import com.dodamdodam.backend.TestcontainersConfiguration;
import com.dodamdodam.backend.auth.session.AuthenticatedSession;
import com.dodamdodam.backend.auth.session.AuthenticatedSessionService;
import com.dodamdodam.backend.auth.session.SessionSecurityRepository;
import com.dodamdodam.backend.conversation.application.AllowedTextPolicy;
import com.dodamdodam.backend.conversation.application.ConversationClosureCoordinator;
import com.dodamdodam.backend.conversation.application.ConversationService;
import com.dodamdodam.backend.conversation.application.TurnAcceptanceService;
import com.dodamdodam.backend.conversation.application.TurnResultService;
import com.dodamdodam.backend.conversation.domain.TextVisibility;
import com.dodamdodam.backend.conversation.domain.TurnStatus;
import com.dodamdodam.backend.conversation.dto.StartConversationRequest;
import com.dodamdodam.backend.conversation.infrastructure.ConversationRepository;
import com.jayway.jsonpath.JsonPath;
import jakarta.servlet.http.Cookie;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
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
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.handler;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@Import({TestcontainersConfiguration.class, ConversationCreationContractTests.ResponseGate.class})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.session.jdbc.cleanup-cron=-")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ConversationResumeContractTests {

    private static final String PATH = "/api/v1/children/{childId}/conversations/{conversationId}/resume";
    private static final OffsetDateTime NOW = OffsetDateTime.parse("2026-10-03T09:00:00.123456+09:00");

    private static final String LARGE_TEXT = "known-test-text".repeat(4096);

    @Autowired private JsonMapper json;
    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @MockitoSpyBean private JdbcIndexedSessionRepository sessions;
    @Autowired private ConversationClosureCoordinator closure;
    @Autowired private ConversationCreationContractTests.ResponseGate responseGate;
    @Autowired @Qualifier("cookieSerializer") private CookieSerializer cookies;
    @Autowired private SessionSecurityRepository security;
    @Autowired private ConversationService creation;
    @Autowired private TurnAcceptanceService acceptance;
    @Autowired private TurnResultService results;
    @MockitoSpyBean private ConversationRepository repository;
    @LocalServerPort private int port;

    private UUID accountId;
    private final UUID startKey = UUID.randomUUID();
    private AuthenticatedSession original;
    private String sessionId;
    private UUID childId;
    private UUID conversationId;
    private AuthenticatedSession login;
    private Cookie session;
    private Cookie csrf;
    private String token;

    @BeforeEach
    void prepare() throws Exception {
        jdbc.update("DELETE FROM auth_rate_limits WHERE action = 'API_IP'");
        doReturn(NOW).when(repository).currentTime();
        accountId = createAccount();
        childId = createChild(accountId);
        // 시작한 문맥과 다른 로그인에서 PIN이나 시작 키 없이 이어하기를 요청한다.
        original = security.createLoginContext(accountId, null);
        conversationId = creation.create(original, childId, new StartConversationRequest(startKey))
                .result().conversationId();
        login = security.createLoginContext(accountId, null);
        sessionId = storeSession(login);
        session = cookieFor(sessionId);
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
        var call = httpResume(body);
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
        var otherAccount = createAccount();
        var otherChild = createChild(otherAccount);
        var otherLogin = security.createLoginContext(otherAccount, null);
        var otherId = creation.create(otherLogin, otherChild, new StartConversationRequest(UUID.randomUUID()))
                .result().conversationId();
        var call = switch (kind) {
            case "FOREIGN" -> post(PATH, childId, conversationId)
                    .cookie(cookieFor(storeSession(otherLogin)), csrf)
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

    @Test
    void newLoginRequiresExplicitResume() throws Exception {
        var ownerLink = link(original);
        mockMvc.perform(start(session, UUID.randomUUID())).andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("ACTIVE_CONVERSATION_EXISTS"))
                .andExpect(jsonPath("$.error.activeConversationId").value(conversationId.toString()));
        error(start(session, startKey), 403, "CHILD_SESSION_REQUIRED");
        doReturn(NOW.plusMinutes(1)).when(repository).currentTime();
        mockMvc.perform(resume()).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.conversationId").value(conversationId.toString()));
        var first = link(login);
        doReturn(NOW.plusMinutes(2)).when(repository).currentTime();
        mockMvc.perform(start(session, startKey)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.conversationId").value(conversationId.toString()));

        var other = security.createLoginContext(createAccount(), null);
        var denied = mockMvc.perform(resumeAs(cookieFor(storeSession(other)))).andExpect(status().isNotFound())
                .andReturn().getResponse();
        assertErrorBody(denied.getContentAsString(), denied.getHeader("X-Request-ID"), "RESOURCE_NOT_FOUND");
        assertThat(linkCount()).isEqualTo(2);
        assertThat(link(original)).isEqualTo(ownerLink);
        assertThat(link(login)).isEqualTo(first);
    }

    @Test
    @Timeout(30)
    void concurrentResumeKeepsFirstBinding() throws Exception {
        var ownerLink = link(original);
        doReturn(NOW.plusMinutes(1)).when(repository).currentTime();
        resumeTogether(session, session);
        var first = link(login);
        assertThat(first).containsEntry("end_recovery_until", null);
        assertThat(first.get("bound_at")).isNotEqualTo(ownerLink.get("bound_at"));
        doReturn(NOW.plusMinutes(2)).when(repository).currentTime();
        resumeTogether(cookieFor(storeSession(original)), session);
        assertThat(linkCount()).isEqualTo(2);
        assertThat(link(original)).isEqualTo(ownerLink);
        assertThat(link(login)).isEqualTo(first);
    }

    private void resumeTogether(Cookie first, Cookie second) throws Exception {
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var requests = List.of(first, second).stream().map(cookie -> workers.submit(() -> {
                var call = resumeAs(cookie);
                ready.countDown();
                assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
                return mockMvc.perform(call).andExpect(status().isOk())
                        .andExpect(jsonPath("$.data.conversationId").value(conversationId.toString()));
            })).toList();
            try {
                assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            } finally {
                start.countDown();
            }
            for (var request : requests) {
                request.get(10, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void sameDayRestartDoesNotReopenOldConversation() throws Exception {
        saveVisibleTurn("known-test-text");
        endConversation();
        var oldLink = link(original);
        assertThat(oldLink.get("end_recovery_until")).isNotNull();
        var created = mockMvc.perform(start(cookieFor(storeSession(original)), UUID.randomUUID()))
                .andExpect(status().isCreated()).andReturn().getResponse();
        var newId = UUID.fromString(JsonPath.read(created.getContentAsString(), "$.data.conversationId"));
        assertThat(newId).isNotEqualTo(conversationId);

        // B가 과거 ID로 재진입해도 종료 복구 권한을 얻지 못한다.
        var rejected = error(resume(), 409, "CONVERSATION_ENDED");
        assertThat(rejected.getContentAsString()).doesNotContain("known-test-text", "\"turns\"");
        mockMvc.perform(request(childId, newId)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.conversationId").value(newId.toString()))
                .andExpect(jsonPath("$.data.turns").isEmpty());
        assertThat(link(original)).isEqualTo(oldLink);
        assertThat(jdbc.queryForList("""
                SELECT conversation_id FROM conversation_session_links WHERE session_security_id = ?
                """, UUID.class, login.securityContextId())).containsExactly(newId);
    }

    private MockHttpServletRequestBuilder start(Cookie browser, UUID key) {
        return post("/api/v1/children/{childId}/conversations", childId).cookie(browser, csrf)
                .header("X-XSRF-TOKEN", token).contentType("application/json")
                .content("{\"clientRequestId\":\"" + key + "\"}");
    }

    private MockHttpServletRequestBuilder resumeAs(Cookie browser) {
        return post(PATH, childId, conversationId).cookie(browser, csrf).header("X-XSRF-TOKEN", token);
    }

    private Map<String, Object> link(AuthenticatedSession context) {
        return jdbc.queryForMap("""
                SELECT bound_at, end_recovery_until FROM conversation_session_links
                WHERE conversation_id = ? AND session_security_id = ?
                """, conversationId, context.securityContextId());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @Timeout(30)
    void processingSnapshotStaysConsistent(boolean success) throws Exception {
        // 아직 응답하지 않은 101번째 발화와 다른 대화의 발화를 함께 준비한다.
        assertThat(jdbc.update("""
                INSERT INTO conversation_turns (id, conversation_id, client_request_id, request_hash,
                    sequence, status, child_text, child_text_visibility, reply_text_visibility,
                    created_at, processing_deadline_at, completed_at)
                SELECT gen_random_uuid(), ?, gen_random_uuid(), repeat('a', 64),
                    n, 'SUCCEEDED', 'test-' || n, 'VISIBLE', 'OMITTED', ?, ?, ?
                FROM generate_series(100, 1, -1) AS n
                """, conversationId, NOW, NOW.plusSeconds(30), NOW)).isEqualTo(100);
        var otherAccount = createAccount();
        var child = createChild(otherAccount);
        var foreign = security.createLoginContext(otherAccount, null);
        var other = creation.create(foreign, child, new StartConversationRequest(UUID.randomUUID())).result();
        var foreignTurn = acceptance.accept(foreign, child, other.conversationId(), UUID.randomUUID(), new byte[] {1});
        var accepted = acceptTurn();
        assertThat(accepted.turn().sequence()).isEqualTo(101);
        var permit = accepted.completionPermit().orElseThrow();
        var pause = responseGate.pauseNext();
        try (var worker = Executors.newSingleThreadExecutor()) {
            var pending = worker.submit(() -> mockMvc.perform(resume()).andExpect(status().isOk())
                    .andReturn().getResponse());
            try {
                assertThat(pause.ready.await(10, TimeUnit.SECONDS)).isTrue();
                // 첫 조회 커밋 이후 결과가 저장돼도 이미 만든 목록과 processingTurnId는 한 시점이어야 한다.
                doReturn(NOW.plusSeconds(1)).when(repository).currentTime();
                var saved = success ? results.succeed(permit, null, null)
                        : results.fail(permit, "AI_UPSTREAM_FAILED", null, null);
                assertThat(saved.changed()).isTrue();
            } finally {
                pause.resume.countDown();
            }
            var before = pending.get(10, TimeUnit.SECONDS).getContentAsString();
            var after = mockMvc.perform(resume()).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            assertSnapshot(before, accepted.turn().turnId(), "PROCESSING");
            assertSnapshot(after, accepted.turn().turnId(), success ? "SUCCEEDED" : "FAILED");
            assertThat(List.of(before, after)).allSatisfy(body ->
                    assertThat(body).doesNotContain(foreignTurn.turn().turnId().toString()));
        } finally {
            responseGate.reset();
        }
    }

    private void assertSnapshot(String body, UUID turn, String status) {
        Map<String, Object> data = JsonPath.read(body, "$.data");
        List<Map<String, Object>> turns = JsonPath.read(body, "$.data.turns");
        assertThat(turns).extracting(row -> row.get("sequence"))
                .containsExactlyElementsOf(IntStream.rangeClosed(1, 101).boxed().toList());
        assertThat(turns).extracting(row -> row.get("turnId")).doesNotHaveDuplicates();
        for (int index = 0; index < 100; index++) {
            assertThat(turns.get(index)).containsEntry("childText", "test-" + (index + 1));
        }
        assertThat(turns.getLast()).containsEntry("turnId", turn.toString()).containsEntry("status", status);
        var processing = turns.stream().filter(row -> "PROCESSING".equals(row.get("status")))
                .map(row -> row.get("turnId")).toList();
        assertThat(processing).hasSizeLessThanOrEqualTo(1);
        assertThat(data).containsEntry("processingTurnId", processing.stream().findFirst().orElse(null));
        assertThat(body).doesNotContain("\"audio\"", "topicSuggestions", "requestHash", "clientRequestId");
    }

    @Test
    void authorizedResumeReturnsEntireLargeTurn() throws Exception {
        saveVisibleTurn(LARGE_TEXT);
        try (var client = HttpClient.newHttpClient()) {
            var response = client.send(httpResume(HttpRequest.BodyPublishers.noBody()),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(json.readTree(response.body()).at("/data/turns/0/childText").asString()).isEqualTo(LARGE_TEXT);
        }
    }

    @ParameterizedTest
    @CsvSource({"REVOKED,401,AUTHENTICATION_REQUIRED", "DELETED,401,AUTHENTICATION_REQUIRED",
            "OWNER,404,RESOURCE_NOT_FOUND", "LINK,403,CHILD_SESSION_REQUIRED",
            "ENDED,409,CONVERSATION_ENDED", "MIDNIGHT,403,SERVICE_HOURS_CLOSED",
            "STORE,503,AUTH_STATE_UNAVAILABLE"})
    @Timeout(30)
    void delayedResumeNeverLeaksBody(String change, int status, String code) throws Exception {
        // 실제 서블릿 버퍼보다 큰 허용 발화를 준비해 첫 바이트부터 보호되는지 확인한다.
        saveVisibleTurn(LARGE_TEXT);
        var call = httpResume(HttpRequest.BodyPublishers.noBody());
        var pause = responseGate.pauseNext();
        try (var client = HttpClient.newHttpClient()) {
            var pending = client.sendAsync(call, HttpResponse.BodyHandlers.ofString());
            try {
                assertThat(pause.ready.await(10, TimeUnit.SECONDS)).isTrue();
                assertThat(linkCount()).isEqualTo(2);
                switch (change) {
                    case "REVOKED" -> assertThat(security.revokeCurrentContext(accountId, login.securityContextId())).isTrue();
                    case "DELETED" -> sessions.deleteById(sessionId);
                    case "OWNER" -> assertThat(jdbc.update("UPDATE children SET account_id = ? WHERE id = ?",
                            createAccount(), childId)).isOne();
                    case "LINK" -> assertThat(jdbc.update("""
                            DELETE FROM conversation_session_links WHERE conversation_id = ? AND session_security_id = ?
                            """, conversationId, login.securityContextId())).isOne();
                    case "ENDED" -> endConversation();
                    case "MIDNIGHT" -> doReturn(NOW.plusDays(1).withHour(0)).when(repository).currentTime();
                    case "STORE" -> doThrow(new DataAccessResourceFailureException("test-store"))
                            .when(sessions).findById(sessionId);
                    default -> throw new AssertionError(change);
                }
            } finally {
                pause.resume.countDown();
            }
            var response = pending.get(15, TimeUnit.SECONDS);
            var headers = response.headers();
            assertThat(response.statusCode()).isEqualTo(status);
            assertErrorBody(response.body(), headers.firstValue("X-Request-ID").orElseThrow(), code);
            assertThat(response.body()).doesNotContain("known-test-text", "\"data\"", "\"turns\"",
                    conversationId.toString(), "test-store");
            assertThat(headers.firstValue("Location")).isEmpty();
            assertThat(headers.firstValue("Cache-Control").orElseThrow()).contains("no-store");
            assertThat(headers.firstValue("Access-Control-Allow-Origin")).contains("http://localhost:5173");
            headers.firstValueAsLong("Content-Length").ifPresent(length ->
                    assertThat(length).isEqualTo(response.body().getBytes(StandardCharsets.UTF_8).length));
            assertThat(headers.allValues("Set-Cookie").stream().filter(value -> value.startsWith("JSESSIONID="))
                    .map(MockCookie::parse)).allSatisfy(cookie -> assertThat(cookie.getMaxAge()).isZero());
            if ("LINK".equals(change)) {
                assertThat(linkCount()).isOne();
            }
        } finally {
            responseGate.reset();
        }
    }

    @ParameterizedTest
    @CsvSource({"ENDED,409,CONVERSATION_ENDED", "CLOSING,409,CONVERSATION_CLOSING",
            "MIDNIGHT,403,SERVICE_HOURS_CLOSED", "DELETED,401,AUTHENTICATION_REQUIRED",
            "LINK,403,CHILD_SESSION_REQUIRED"})
    @Timeout(30)
    void rechecksResumeAfterCookieRenewalLookup(String change, int status, String code) throws Exception {
        saveVisibleTurn(LARGE_TEXT);
        if ("CLOSING".equals(change)) {
            acceptTurn();
        }
        var call = httpResume(HttpRequest.BodyPublishers.noBody());
        var response = CookieRenewalGate.send(sessions, sessionId, call, client -> {
            assertThat(linkCount()).isEqualTo(2);
            if ("MIDNIGHT".equals(change)) {
                doReturn(NOW.plusDays(1).withHour(0).withNano(0)).when(repository).currentTime();
                return;
            }
            if ("DELETED".equals(change)) {
                sessions.deleteById(sessionId);
                return;
            }
            if ("LINK".equals(change)) {
                jdbc.update("DELETE FROM conversation_session_links WHERE session_security_id = ?", login.securityContextId());
                return;
            }
            // 두 연결이 모두 커밋된 뒤 대화를 시작한 세션에서 종료한다.
            doReturn(NOW.plusSeconds(2)).when(repository).currentTime();
            var owner = cookieFor(storeSession(original));
            var end = HttpRequest.newBuilder(call.uri().resolve("end")).timeout(Duration.ofSeconds(5))
                    .header("Cookie", "JSESSIONID=" + owner.getValue() + "; XSRF-TOKEN=" + csrf.getValue())
                    .header("X-XSRF-TOKEN", token).POST(HttpRequest.BodyPublishers.noBody()).build();
            var ended = client.sendAsync(end, HttpResponse.BodyHandlers.ofString()).join();
            assertThat(ended.statusCode()).as(ended.body()).isEqualTo("ENDED".equals(change) ? 200 : 202);
            assertThat(jdbc.queryForObject("SELECT status FROM conversations WHERE id = ?",
                    String.class, conversationId)).isEqualTo(change);
        });

        assertThat(response.statusCode()).isEqualTo(status);
        assertErrorBody(response.body(), response.headers().firstValue("X-Request-ID").orElseThrow(), code);
        assertThat(response.body()).doesNotContain("known-test-text", conversationId.toString(), "\"turns\"");
        assertThat(response.headers().allValues("Set-Cookie").stream().filter(value -> value.startsWith("JSESSIONID="))
                .map(MockCookie::parse)).allSatisfy(cookie -> assertThat(cookie.getMaxAge()).isZero());
        if ("LINK".equals(change)) {
            assertThat(linkCount()).isOne();
        }
    }

    private HttpRequest httpResume(HttpRequest.BodyPublisher body) {
        var uri = URI.create("http://localhost:" + port + "/api/v1/children/" + childId
                + "/conversations/" + conversationId + "/resume");
        return HttpRequest.newBuilder(uri).version(HttpClient.Version.HTTP_1_1)
                .timeout(Duration.ofSeconds(15)).header("X-XSRF-TOKEN", token)
                .header("Origin", "http://localhost:5173")
                .header("Cookie", "JSESSIONID=" + session.getValue() + "; XSRF-TOKEN=" + csrf.getValue())
                .POST(body).build();
    }

    private TurnAcceptanceService.Acceptance acceptTurn() {
        return acceptance.accept(original, childId, conversationId, UUID.randomUUID(), new byte[] {1});
    }

    private void saveVisibleTurn(String text) {
        var accepted = acceptTurn();
        doReturn(NOW.plusSeconds(1)).when(repository).currentTime();
        var visible = new AllowedTextPolicy().select(TextVisibility.VISIBLE, true, true, text);
        assertThat(results.succeed(accepted.completionPermit().orElseThrow(), visible, null).status())
                .isEqualTo(TurnStatus.SUCCEEDED);
    }

    private void endConversation() {
        doReturn(NOW.plusSeconds(2)).when(repository).currentTime();
        var end = closure.reconcile(accountId, childId, conversationId, ConversationClosureCoordinator.Trigger.REQUEST_END);
        assertThat(end.state().status()).isEqualTo("ENDED");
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

    private void assertErrorBody(String body, String requestId, String code, String... fields) {
        assertThat(body).as("공통 오류 JSON 본문 (%s)", code).isNotBlank();
        // 응답 뒤에 다른 JSON이나 부분 본문이 이어져도 실패해야 한다.
        Map<String, Object> envelope = json.readerFor(Map.class)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readValue(body);
        Map<String, Object> error = JsonPath.read(body, "$.error");
        List<Map<String, Object>> details = JsonPath.read(body, "$.error.fields");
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

    @Test
    void lockPreservesActiveLink() throws Exception {
        mockMvc.perform(resume()).andExpect(status().isOk());
        String links = """
                SELECT session_security_id, conversation_id, bound_at, end_recovery_until
                FROM conversation_session_links WHERE conversation_id = ? ORDER BY session_security_id
                """;
        var before = jdbc.queryForList(links, conversationId);
        assertThat(before).hasSize(2);

        mockMvc.perform(post("/api/v1/guardian/lock").cookie(session, csrf).header("X-XSRF-TOKEN", token))
                .andExpect(status().isNoContent());

        // resume이 잃어버린 연결을 다시 만들기 전에 원래 두 연결을 확인한다.
        assertThat(linkCount()).isEqualTo(2);
        assertThat(jdbc.queryForList(links, conversationId)).isEqualTo(before);
        assertThat(jdbc.queryForObject("SELECT status FROM conversations WHERE id = ?",
                String.class, conversationId)).isEqualTo("ACTIVE");
        var response = mockMvc.perform(resume()).andExpect(status().isOk()).andReturn().getResponse();
        Map<String, Object> data = JsonPath.read(response.getContentAsString(), "$.data");
        assertThat(data).containsEntry("conversationId", conversationId.toString()).containsEntry("status", "ACTIVE");
    }

    private int linkCount() {
        return jdbc.queryForObject("""
                SELECT count(*) FROM conversation_session_links WHERE conversation_id = ? OR session_security_id = ?
                """, Integer.class, conversationId, login.securityContextId());
    }

    private UUID createAccount() {
        var id = UUID.randomUUID();
        jdbc.update("INSERT INTO accounts (id, email) VALUES (?, ?)", id, id + "@example.invalid");
        return id;
    }

    private UUID createChild(UUID owner) {
        var id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO children (id, account_id, name, nickname, birth_date, gender, character_id)
                VALUES (?, ?, '가나', '별이', DATE '2020-05-12', 'FEMALE', 'dodam-girl')
                """, id, owner);
        return id;
    }

    private String storeSession(AuthenticatedSession current) {
        Session stored = sessions.createSession();
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(current.accountId().toString(),
                null, List.of(new SimpleGrantedAuthority("ROLE_USER"))));
        stored.setAttribute(AuthenticatedSessionService.ACCOUNT_ID, current.accountId());
        stored.setAttribute(AuthenticatedSessionService.SECURITY_CONTEXT_ID, current.securityContextId());
        stored.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY, context);
        return stored.getId();
    }

    private Cookie cookieFor(String id) {
        var response = new MockHttpServletResponse();
        cookies.writeCookieValue(new CookieSerializer.CookieValue(new MockHttpServletRequest(), response, id));
        return MockCookie.parse(Objects.requireNonNull(response.getHeader("Set-Cookie")));
    }
}
