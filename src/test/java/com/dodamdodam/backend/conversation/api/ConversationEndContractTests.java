package com.dodamdodam.backend.conversation.api;

import com.dodamdodam.backend.TestcontainersConfiguration;
import com.dodamdodam.backend.auth.infrastructure.EmailVerificationKeys;
import com.dodamdodam.backend.auth.session.AuthenticatedSession;
import com.dodamdodam.backend.auth.session.AuthenticatedSessionService;
import com.dodamdodam.backend.auth.session.SessionSecurityRepository;
import com.dodamdodam.backend.conversation.application.AllowedTextPolicy;
import com.dodamdodam.backend.conversation.application.ConversationClosureCoordinator;
import com.dodamdodam.backend.conversation.application.ConversationClosureCoordinator.Trigger;
import com.dodamdodam.backend.conversation.application.ConversationResumeService;
import com.dodamdodam.backend.conversation.application.ConversationService;
import com.dodamdodam.backend.conversation.application.TurnAcceptanceService;
import com.dodamdodam.backend.conversation.application.TurnResultService;
import com.dodamdodam.backend.conversation.domain.TextVisibility;
import com.dodamdodam.backend.conversation.domain.TurnStatus;
import com.dodamdodam.backend.conversation.dto.StartConversationRequest;
import com.dodamdodam.backend.conversation.exception.ConversationException;
import com.dodamdodam.backend.conversation.infrastructure.ConversationClosureRepository;
import com.dodamdodam.backend.conversation.infrastructure.ConversationClosureRepository.ClosureState;
import com.dodamdodam.backend.conversation.infrastructure.ConversationRepository;
import com.jayway.jsonpath.JsonPath;
import jakarta.servlet.http.Cookie;
import java.io.ByteArrayInputStream;
import java.net.InetAddress;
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
import java.util.concurrent.TimeUnit;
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
import org.springframework.http.MediaType;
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
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.handler;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@Import({TestcontainersConfiguration.class, ConversationCreationContractTests.ResponseGate.class})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.session.jdbc.cleanup-cron=-")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ConversationEndContractTests {

    private static final String PATH = "/api/v1/children/{childId}/conversations/{conversationId}/end";
    private static final OffsetDateTime START = OffsetDateTime.parse("2026-10-03T09:00:00.123456+09:00");
    private static final OffsetDateTime MIDNIGHT = OffsetDateTime.parse("2026-10-04T00:00:00+09:00");

    @LocalServerPort private int port;
    @Autowired private ConversationCreationContractTests.ResponseGate responseGate;
    @Autowired private EmailVerificationKeys keys;
    @Autowired private ConversationClosureCoordinator coordinator;
    @Autowired private ConversationResumeService resumes;
    @MockitoSpyBean private ConversationClosureRepository closures;
    @Autowired private MockMvc mockMvc;
    @Autowired private JsonMapper json;
    @Autowired private JdbcTemplate jdbc;
    @MockitoSpyBean private JdbcIndexedSessionRepository sessions;
    @Autowired @Qualifier("cookieSerializer") private CookieSerializer cookies;
    @Autowired private SessionSecurityRepository security;
    @Autowired private ConversationService creation;
    @Autowired private TurnAcceptanceService acceptance;
    @Autowired private TurnResultService results;
    @MockitoSpyBean private ConversationRepository repository;

    private AuthenticatedSession login;
    private UUID childId;
    private UUID conversationId;
    private String sessionId;
    private Cookie session;
    private Cookie csrf;
    private String token;

    @BeforeEach
    void prepare() throws Exception {
        jdbc.update("DELETE FROM auth_rate_limits WHERE action = 'API_IP'");
        var accountId = createAccount();
        childId = createChild(accountId);
        // 미연결 오류를 피하도록 대화 시작과 종료에 같은 로그인 문맥을 사용한다.
        login = security.createLoginContext(accountId, null);
        sessionId = storeSession(login);
        session = cookieFor(sessionId);
        var response = mockMvc.perform(get("/api/v1/auth/csrf").cookie(session))
                .andExpect(status().isOk()).andReturn().getResponse();
        csrf = Objects.requireNonNull(response.getCookie("XSRF-TOKEN"));
        token = JsonPath.read(response.getContentAsString(), "$.token");

        doReturn(START).when(repository).currentTime();
        conversationId = creation.create(login, childId, new StartConversationRequest(UUID.randomUUID()))
                .result().conversationId();
        doReturn(START.plusSeconds(2)).when(repository).currentTime();
    }

    @Test
    void endsWithoutPinOrBody() throws Exception {
        assertFinalReceipt("2026-10-03T09:00:02+09:00", "EMPTY");
    }

    @Test
    void returnsPendingThenFinalOnSamePost() throws Exception {
        doReturn(START.plusSeconds(1)).when(repository).currentTime();
        var accepted = acceptance.accept(login, childId, conversationId, UUID.randomUUID(), new byte[] {1});
        var permit = accepted.completionPermit().orElseThrow();

        doReturn(START.plusSeconds(2)).when(repository).currentTime();
        assertPendingReceipt();

        // 종료 요청과 재조회 사이에 발화가 완료되면 실제 완료 시각과 요약 대기 상태만 공개한다.
        doReturn(START.plusSeconds(3)).when(repository).currentTime();
        var visible = new AllowedTextPolicy().select(TextVisibility.VISIBLE, true, true, "테스트 발화");
        assertThat(results.succeed(permit, visible, null).status()).isEqualTo(TurnStatus.SUCCEEDED);

        doReturn(START.plusSeconds(4)).when(repository).currentTime();
        assertFinalReceipt("2026-10-03T09:00:03+09:00", "PENDING");
    }

    @ParameterizedTest
    @ValueSource(strings = {" ", "{}", "null"})
    void rejectsInvalidEndRequests(String body) throws Exception {
        assertError(endRequest().contentType(MediaType.APPLICATION_JSON).content(body),
                400, "VALIDATION_FAILED", "body");
    }

    @Test
    void rejectsChunkedBodyWithoutContentLength() throws Exception {
        // MockMvc는 본문 길이를 계산하므로 실제 HTTP/1.1로 길이 미상의 공백 한 바이트를 보낸다.
        var body = HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(new byte[] {32}));
        assertThat(body.contentLength()).isNegative();
        var request = httpEnd(body);
        var before = snapshot();
        try (var client = HttpClient.newHttpClient()) {
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).isEqualTo(400);
            assertThat(response.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
            assertThat(response.headers().firstValue("Location")).isEmpty();
            assertErrorBody(response.body(), response.headers().firstValue("X-Request-ID").orElseThrow(),
                    "VALIDATION_FAILED", "body");
        }
        assertThat(snapshot()).isEqualTo(before);
    }

    @ParameterizedTest
    @ValueSource(strings = {"1-1-1-1-1", "11111111-1111-4111-8111-111111111111\n"})
    void rejectsMalformedChildId(String value) throws Exception {
        assertError(request(session, value, conversationId), 400, "VALIDATION_FAILED", "childId");
    }

    @ParameterizedTest
    @ValueSource(strings = {"1-1-1-1-1", "11111111-1111-4111-8111-111111111111\n"})
    void rejectsMalformedConversationId(String value) throws Exception {
        assertError(request(session, childId, value), 400, "VALIDATION_FAILED", "conversationId");
    }

    @Test
    void missingCsrfPrecedesAuthenticationAndBodyValidation() throws Exception {
        assertError(post(PATH, childId, conversationId).content(" "), 403, "CSRF_INVALID");
    }

    @Test
    void rejectsWrongCsrfEvenWithValidLogin() throws Exception {
        assertError(post(PATH, childId, conversationId).cookie(session, csrf)
                .header("X-XSRF-TOKEN", token + "x").content("{}"), 403, "CSRF_INVALID");
    }

    @Test
    void requiresLoginBeforeBodyValidation() throws Exception {
        assertError(post(PATH, childId, conversationId).cookie(csrf).header("X-XSRF-TOKEN", token)
                .content("{}"), 401, "AUTHENTICATION_REQUIRED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"REVOKED", "EXPIRED"})
    void rejectsInvalidLoginBeforeBodyValidation(String change) throws Exception {
        if (change.equals("REVOKED")) {
            assertThat(security.revokeCurrentContext(login.accountId(), login.securityContextId())).isTrue();
        } else {
            assertThat(jdbc.update("""
                    UPDATE session_security SET created_at = clock_timestamp() - INTERVAL '2 minutes',
                        expires_at = clock_timestamp() - INTERVAL '1 second' WHERE id = ?
                    """, login.securityContextId())).isOne();
        }
        assertError(endRequest().content(" "), 401, "AUTHENTICATION_REQUIRED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"FOREIGN", "MISMATCH", "UNKNOWN_CHILD", "UNKNOWN_CONVERSATION"})
    void hidesUnownedOrMissingResources(String kind) throws Exception {
        var otherAccount = createAccount();
        var otherChild = createChild(otherAccount);
        var other = security.createLoginContext(otherAccount, null);
        var otherId = creation.create(other, otherChild, new StartConversationRequest(UUID.randomUUID()))
                .result().conversationId();
        var call = switch (kind) {
            case "FOREIGN" -> request(cookieFor(storeSession(other)), childId, conversationId);
            case "MISMATCH" -> request(session, childId, otherId);
            case "UNKNOWN_CHILD" -> request(session, UUID.randomUUID(), conversationId);
            case "UNKNOWN_CONVERSATION" -> request(session, childId, UUID.randomUUID());
            default -> throw new AssertionError(kind);
        };
        var response = assertError(call, 404, "RESOURCE_NOT_FOUND");
        assertThat(response.getContentAsString()).doesNotContain(otherChild.toString(), otherId.toString());
    }

    @Test
    void rejectsUnlinkedLoginWithoutCreatingLink() throws Exception {
        var other = security.createLoginContext(login.accountId(), null);
        assertError(request(cookieFor(storeSession(other)), childId, conversationId), 403, "CHILD_SESSION_REQUIRED");
    }

    @Test
    void rejectsLinkBoundAtFirstEndAndRollsBackClosure() throws Exception {
        var second = security.createLoginContext(login.accountId(), null);
        var storedId = storeSession(second);
        // 고정 시계를 전진시키지 않아 같은 시각에 연결하고 최초 종료를 요청한다.
        resumes.resume(second, childId, conversationId, storedId);
        assertError(request(cookieFor(storedId), childId, conversationId), 403, "CHILD_SESSION_REQUIRED");
    }

    @ParameterizedTest
    @ValueSource(longs = {0, 1})
    void rejectsExpiredRecovery(long micros) throws Exception {
        var state = beginEnd();
        assertThat(state.status()).isEqualTo("ENDED");
        doReturn(state.endedAt().plusSeconds(600).plusNanos(micros * 1_000)).when(repository).currentTime();
        assertError(endRequest(), 403, "CHILD_SESSION_REQUIRED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"MANUAL", "MIDNIGHT"})
    void confirmsCompletedEndAfterMidnight(String reason) throws Exception {
        if (reason.equals("MANUAL")) {
            doReturn(MIDNIGHT.minusSeconds(1)).when(repository).currentTime();
            assertThat(beginEnd().status()).isEqualTo("ENDED");
        }
        doReturn(MIDNIGHT.plusSeconds(1)).when(repository).currentTime();
        var endedAt = reason.equals("MANUAL") ? "2026-10-03T23:59:59+09:00" : "2026-10-04T00:00:01+09:00";
        assertFinalReceipt(endedAt, "EMPTY");
        assertBoundary(reason);
    }

    @ParameterizedTest
    @ValueSource(strings = {"MANUAL", "MIDNIGHT"})
    void keepsOriginalBoundaryWhileProcessingAfterMidnight(String reason) throws Exception {
        doReturn(MIDNIGHT.minusSeconds(2)).when(repository).currentTime();
        var accepted = acceptance.accept(login, childId, conversationId, UUID.randomUUID(), new byte[] {1});
        assertThat(accepted.completionPermit()).isPresent();
        if (reason.equals("MANUAL")) {
            doReturn(MIDNIGHT.minusSeconds(1)).when(repository).currentTime();
            assertThat(beginEnd().status()).isEqualTo("CLOSING");
        }
        doReturn(MIDNIGHT.plusSeconds(1)).when(repository).currentTime();
        assertPendingReceipt();
        assertBoundary(reason);
    }

    @Test
    void rateLimitPrecedesCsrfAndKeepsRetryAfter() throws Exception {
        // 이 요청 전용 주소의 예산만 소진해 다른 테스트의 요청량에는 영향을 주지 않는다.
        var ip = "192.0.2.87";
        var key = keys.rateHasher().apiIp(InetAddress.ofLiteral(ip));
        jdbc.update("""
                INSERT INTO auth_rate_limits (action, key_hash, window_started_at, attempt_count, expires_at)
                VALUES ('API_IP', ?, clock_timestamp(), ?, clock_timestamp() + INTERVAL '60 seconds')
                """, key.keyHash(), key.action().capacity());
        try {
            var call = post(PATH, childId, conversationId).with(request -> {
                request.setRemoteAddr(ip);
                return request;
            });
            var response = assertError(call, 429, "RATE_LIMITED");
            assertThat(Long.parseLong(response.getHeader("Retry-After"))).isPositive();
        } finally {
            jdbc.update("DELETE FROM auth_rate_limits WHERE action = 'API_IP' AND key_hash = ?", key.keyHash());
        }
    }

    @Test
    void distinguishesSessionStoreFailure() throws Exception {
        doThrow(new DataAccessResourceFailureException("test")).when(sessions).findById(anyString());
        assertError(endRequest(), 503, "AUTH_STATE_UNAVAILABLE");
    }

    @Test
    void rollsBackBusinessStorageFailure() throws Exception {
        // 종료 전이 후 복구 권한 저장에서 실패해도 인증 오류로 바뀌거나 부분 커밋되면 안 된다.
        ConversationClosureRepository target = AopTestUtils.getUltimateTargetObject(closures);
        doThrow(new ConversationException(new DataAccessResourceFailureException("test")))
                .when(target).grantRecovery(eq(childId), eq(conversationId), any(), any());
        assertError(endRequest(), 500, "INTERNAL_ERROR");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void rejectsTurnAndResumeAfterEnd(boolean processing) throws Exception {
        var key = UUID.randomUUID();
        if (processing) {
            acceptAt(START.plusSeconds(1), key);
            doReturn(START.plusSeconds(2)).when(repository).currentTime();
            assertPendingReceipt();
        } else {
            assertFinalReceipt("2026-10-03T09:00:02+09:00", "EMPTY");
        }
        var code = processing ? "CONVERSATION_CLOSING" : "CONVERSATION_ENDED";
        var before = snapshot();
        for (var candidate : List.of(key, UUID.randomUUID())) {
            var rejected = assertThrows(ConversationException.class,
                    () -> acceptance.accept(login, childId, conversationId, candidate, new byte[] {1}));
            assertThat(rejected.code()).isEqualTo(code);
        }
        mockMvc.perform(post("/api/v1/children/{childId}/conversations/{conversationId}/resume", childId, conversationId)
                .cookie(session, csrf).header("X-XSRF-TOKEN", token))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value(code))
                .andExpect(jsonPath("$.data").doesNotHaveJsonPath());
        assertThat(snapshot()).isEqualTo(before);
    }

    @ParameterizedTest
    @CsvSource({"-1, MANUAL", "0, MIDNIGHT", "1, MIDNIGHT"})
    void manualBeforeMidnightKeepsItsReason(int offset, String reason) throws Exception {
        var turn = acceptAt(MIDNIGHT.minusSeconds(2), UUID.randomUUID());
        doReturn(MIDNIGHT.plusSeconds(offset)).when(repository).currentTime();
        assertPendingReceipt();
        assertBoundary(reason);
        doReturn(MIDNIGHT.plusSeconds(2)).when(repository).currentTime();
        var state = coordinator.reconcile(login.accountId(), childId, conversationId, Trigger.OBSERVE).state();
        assertThat(state.status()).isEqualTo("CLOSING");
        assertThat(jdbc.queryForObject("SELECT processing_deadline_at FROM conversation_turns WHERE id = ?",
                OffsetDateTime.class, turn.turn().turnId())).isAtSameInstantAs(turn.processingDeadlineAt());
        assertThat(results.fail(turn.completionPermit().orElseThrow(), "STT_NO_SPEECH", null, null).changed()).isTrue();
        assertFinalReceipt("2026-10-04T00:00:02+09:00", "EMPTY");
        assertBoundary(reason);
    }

    @Test
    void deadlineEqualityRejectsLateCallback() throws Exception {
        var prior = acceptAt(START.plusSeconds(1), UUID.randomUUID());
        doReturn(START.plusSeconds(2)).when(repository).currentTime();
        assertThat(results.fail(prior.completionPermit().orElseThrow(), "STT_NO_SPEECH", null, null).changed()).isTrue();
        var original = jdbc.queryForMap("SELECT * FROM conversation_turns WHERE id = ?", prior.turn().turnId());
        var turn = acceptAt(START.plusSeconds(3), UUID.randomUUID());
        doReturn(START.plusSeconds(4)).when(repository).currentTime();
        assertPendingReceipt();
        doReturn(turn.processingDeadlineAt().minusNanos(1_000)).when(repository).currentTime();
        assertPendingReceipt();
        doReturn(turn.processingDeadlineAt()).when(repository).currentTime();
        assertFinalReceipt("2026-10-03T09:01:03+09:00", "EMPTY");
        assertThat(jdbc.queryForMap("SELECT status, error_code FROM conversation_turns WHERE id = ?", turn.turn().turnId()))
                .containsEntry("status", "FAILED").containsEntry("error_code", "AI_TIMEOUT");
        assertThat(jdbc.queryForMap("SELECT * FROM conversation_turns WHERE id = ?", prior.turn().turnId()))
                .isEqualTo(original);
        var ended = snapshot();
        doReturn(turn.processingDeadlineAt().plusNanos(1_000)).when(repository).currentTime();
        assertThat(results.succeed(turn.completionPermit().orElseThrow(), null, null).changed()).isFalse();
        assertThat(snapshot()).isEqualTo(ended);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void sameDayRestartWhileSummaryPending(boolean visible) throws Exception {
        var turn = acceptAt(START.plusSeconds(1), UUID.randomUUID());
        var permit = turn.completionPermit().orElseThrow();
        doReturn(START.plusSeconds(2)).when(repository).currentTime();
        if (visible) {
            var text = new AllowedTextPolicy().select(TextVisibility.VISIBLE, true, true, "known-test-text");
            assertThat(results.succeed(permit, text, null).changed()).isTrue();
        } else {
            assertThat(results.fail(permit, "STT_NO_SPEECH", null, null).changed()).isTrue();
        }
        var summary = visible ? "PENDING" : "EMPTY";
        assertFinalReceipt("2026-10-03T09:00:02+09:00", summary);
        var ended = snapshot();
        doReturn(START.plusSeconds(3)).when(repository).currentTime();
        var created = mockMvc.perform(post("/api/v1/children/{childId}/conversations", childId)
                .cookie(session, csrf).header("X-XSRF-TOKEN", token).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("clientRequestId", UUID.randomUUID()))))
                .andExpect(status().isCreated()).andReturn().getResponse();
        var next = UUID.fromString(JsonPath.read(created.getContentAsString(), "$.data.conversationId"));
        assertThat(next).isNotEqualTo(conversationId);
        var active = jdbc.queryForMap("SELECT * FROM conversations WHERE id = ?", next);
        assertThat(active).containsEntry("status", "ACTIVE");
        assertThat(results.fail(permit, "AI_UPSTREAM_FAILED", null, null).changed()).isFalse();
        assertFinalReceipt("2026-10-03T09:00:02+09:00", summary);
        assertThat(snapshot()).isEqualTo(ended);
        assertThat(jdbc.queryForMap("SELECT * FROM conversations WHERE id = ?", next)).isEqualTo(active);
        assertThat(jdbc.queryForList("SELECT id FROM conversation_turns WHERE conversation_id = ?", next)).isEmpty();
    }

    private TurnAcceptanceService.Acceptance acceptAt(OffsetDateTime time, UUID key) {
        doReturn(time).when(repository).currentTime();
        return acceptance.accept(login, childId, conversationId, key, new byte[] {1});
    }

    @ParameterizedTest
    @CsvSource({
            "COMPLETE,200,ENDED", "REVOKED,401,AUTHENTICATION_REQUIRED", "DELETED,401,AUTHENTICATION_REQUIRED",
            "OWNER,404,RESOURCE_NOT_FOUND", "LINK,403,CHILD_SESSION_REQUIRED",
            "EXPIRED,403,CHILD_SESSION_REQUIRED", "STORE,503,AUTH_STATE_UNAVAILABLE"
    })
    @Timeout(35)
    void delayedEndUsesLatestAuthorizedReceipt(String change, int status, String code) throws Exception {
        // 기한 만료는 즉시 종료된 200을, 나머지는 처리 중인 202를 전송 직전에 멈춘다.
        var turn = change.equals("EXPIRED") ? null : acceptAt(START.plusSeconds(1), UUID.randomUUID());
        doReturn(START.plusSeconds(2)).when(repository).currentTime();
        var call = httpEnd(HttpRequest.BodyPublishers.noBody());
        var pause = responseGate.pauseNext();
        try (var client = HttpClient.newHttpClient()) {
            var pending = client.sendAsync(call, HttpResponse.BodyHandlers.ofString());
            try {
                assertThat(pause.ready.await(10, TimeUnit.SECONDS)).isTrue();
                assertThat(jdbc.queryForObject("SELECT status FROM conversations WHERE id = ?", String.class,
                        conversationId)).isEqualTo(turn == null ? "ENDED" : "CLOSING");
                switch (change) {
                    case "COMPLETE" -> {
                        doReturn(START.plusSeconds(3)).when(repository).currentTime();
                        var text = new AllowedTextPolicy().select(TextVisibility.VISIBLE, true, true, "known-test-text");
                        var permit = Objects.requireNonNull(turn).completionPermit().orElseThrow();
                        assertThat(results.succeed(permit, text, null).changed()).isTrue();
                    }
                    case "REVOKED" -> assertThat(security.revokeCurrentContext(login.accountId(),
                            login.securityContextId())).isTrue();
                    case "DELETED" -> sessions.deleteById(sessionId);
                    case "OWNER" -> assertThat(jdbc.update("UPDATE children SET account_id = ? WHERE id = ?",
                            createAccount(), childId)).isOne();
                    case "LINK" -> assertThat(jdbc.update("""
                            DELETE FROM conversation_session_links WHERE conversation_id = ? AND session_security_id = ?
                            """, conversationId, login.securityContextId())).isOne();
                    case "EXPIRED" -> doReturn(START.plusSeconds(602)).when(repository).currentTime();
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
            assertThat(headers.firstValue("Retry-After")).isEmpty();
            assertThat(headers.firstValue("Location")).isEmpty();
            assertThat(headers.firstValue("Cache-Control").orElseThrow()).contains("no-store");
            assertThat(headers.firstValue("Access-Control-Allow-Origin")).contains("http://localhost:5173");
            headers.firstValueAsLong("Content-Length").ifPresent(length ->
                    assertThat(length).isEqualTo(response.body().getBytes(StandardCharsets.UTF_8).length));
            assertThat(response.body()).doesNotContain("known-test-text", "test-store");
            if (status == 200) {
                Map<String, Object> body = json.readerFor(Map.class)
                        .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readValue(response.body());
                assertThat(body).isEqualTo(Map.of("data", Map.of("conversationId", conversationId.toString(),
                        "status", "ENDED", "endedAt", "2026-10-03T09:00:03+09:00", "summaryStatus", "PENDING")));
            } else {
                assertErrorBody(response.body(), headers.firstValue("X-Request-ID").orElseThrow(), code);
                assertThat(headers.allValues("Set-Cookie").stream().filter(value -> value.startsWith("JSESSIONID="))
                        .map(MockCookie::parse)).allSatisfy(cookie -> assertThat(cookie.getMaxAge()).isZero());
            }
            assertThat(jdbc.queryForObject("SELECT end_requested_at FROM conversations WHERE id = ?",
                    OffsetDateTime.class, conversationId)).isAtSameInstantAs(START.plusSeconds(2));
            assertThat(jdbc.queryForObject("SELECT status FROM conversations WHERE id = ?", String.class,
                    conversationId)).isEqualTo(turn == null || status == 200 ? "ENDED" : "CLOSING");
        } finally {
            responseGate.reset();
        }
    }

    @Test
    @Timeout(30)
    void rechecksEndRecoveryAfterCookieRenewalLookup() throws Exception {
        var ended = beginEnd();
        assertThat(ended.status()).isEqualTo("ENDED");
        var until = ended.endedAt().plusSeconds(600);
        doReturn(until.minusNanos(1_000)).when(repository).currentTime();
        var before = snapshot();
        // 조회 시작 시 유효했던 권한도 응답 전에 복구 기한에 도달하면 만료된다.
        var response = CookieRenewalGate.send(sessions, sessionId, httpEnd(HttpRequest.BodyPublishers.noBody()),
                client -> doReturn(until).when(repository).currentTime());

        assertThat(response.statusCode()).isEqualTo(403);
        assertErrorBody(response.body(), response.headers().firstValue("X-Request-ID").orElseThrow(),
                "CHILD_SESSION_REQUIRED");
        assertThat(response.headers().allValues("Set-Cookie")).noneMatch(value -> value.startsWith("JSESSIONID="));
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    @Timeout(30)
    void refreshesPendingEndAfterCookieRenewalLookup() throws Exception {
        var turn = acceptAt(START.plusSeconds(1), UUID.randomUUID());
        doReturn(START.plusSeconds(2)).when(repository).currentTime();
        var call = httpEnd(HttpRequest.BodyPublishers.noBody());
        var response = CookieRenewalGate.send(sessions, sessionId, call, client -> {
            assertThat(jdbc.queryForObject("SELECT status FROM conversations WHERE id = ?",
                    String.class, conversationId)).isEqualTo("CLOSING");
            doReturn(START.plusSeconds(3)).when(repository).currentTime();
            var text = new AllowedTextPolicy().select(TextVisibility.VISIBLE, true, true, "known-test-text");
            assertThat(results.succeed(turn.completionPermit().orElseThrow(), text, null).changed()).isTrue();
        });

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Retry-After")).isEmpty();
        Map<String, Object> body = json.readerFor(Map.class)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readValue(response.body());
        assertThat(body).isEqualTo(Map.of("data", Map.of("conversationId", conversationId.toString(),
                "status", "ENDED", "endedAt", "2026-10-03T09:00:03+09:00", "summaryStatus", "PENDING")));
    }

    private HttpRequest httpEnd(HttpRequest.BodyPublisher body) {
        var url = "http://localhost:" + port + "/api/v1/children/" + childId
                + "/conversations/" + conversationId + "/end";
        return HttpRequest.newBuilder(URI.create(url)).version(HttpClient.Version.HTTP_1_1)
                .timeout(Duration.ofSeconds(15)).header("X-XSRF-TOKEN", token)
                .header("Origin", "http://localhost:5173")
                .header("Cookie", session.getName() + "=" + session.getValue()
                        + "; " + csrf.getName() + "=" + csrf.getValue())
                .POST(body).build();
    }

    private ClosureState beginEnd() {
        return coordinator.reconcile(login.accountId(), childId, conversationId, Trigger.REQUEST_END).state();
    }

    private void assertBoundary(String reason) {
        var expected = reason.equals("MANUAL") ? MIDNIGHT.minusSeconds(1) : MIDNIGHT;
        assertThat(jdbc.queryForObject("SELECT end_reason FROM conversations WHERE id = ?",
                String.class, conversationId)).isEqualTo(reason);
        assertThat(jdbc.queryForObject("SELECT end_requested_at FROM conversations WHERE id = ?",
                OffsetDateTime.class, conversationId)).isAtSameInstantAs(expected);
    }

    private MockHttpServletResponse assertError(MockHttpServletRequestBuilder call, int statusCode,
            String code, String... fields) throws Exception {
        var before = snapshot();
        var result = mockMvc.perform(call).andExpect(status().is(statusCode));
        if (statusCode == 404) {
            // 매핑 누락으로 발생한 404는 소유권 거부로 인정하지 않는다.
            result.andExpect(handler().handlerType(ConversationController.class));
        }
        var response = result.andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andReturn().getResponse();
        assertThat(response.getHeader("Cache-Control")).contains("no-store");
        assertThat(response.getHeader("Location")).isNull();
        if (statusCode != 429) {
            assertThat(response.getHeader("Retry-After")).isNull();
        }
        assertErrorBody(response.getContentAsString(), response.getHeader("X-Request-ID"), code, fields);
        assertThat(snapshot()).isEqualTo(before);
        return response;
    }

    private void assertErrorBody(String body, String requestId, String code, String... fields) {
        Map<String, Object> envelope = json.readerFor(Map.class)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readValue(body);
        assertThat(envelope).containsOnlyKeys("error");
        assertThat(requestId).isNotBlank();
        Map<String, Object> error = JsonPath.read(body, "$.error");
        assertThat(error).containsOnlyKeys("code", "message", "requestId", "fields")
                .containsEntry("code", code).containsEntry("requestId", requestId);
        assertThat((String) error.get("message")).isNotBlank();
        List<Map<String, Object>> details = JsonPath.read(body, "$.error.fields");
        assertThat(details).extracting(detail -> detail.get("field")).containsExactlyElementsOf(List.of(fields));
        for (var detail : details) {
            assertThat(detail).containsOnlyKeys("field", "reason");
            assertThat((String) detail.get("reason")).isNotBlank();
        }
        assertThat(body).doesNotContain(childId.toString(), conversationId.toString(), login.accountId().toString(),
                login.securityContextId().toString(), "ACTIVE", "CLOSING", "ENDED");
    }

    // 요청 예산이나 세션 정리와 별개로, 거부된 요청은 대화·발화·연결을 변경할 수 없다.
    private Map<String, Object> snapshot() {
        return Map.of(
                "conversation", jdbc.queryForMap("SELECT * FROM conversations WHERE id = ?", conversationId),
                "turns", jdbc.queryForList("""
                        SELECT * FROM conversation_turns WHERE conversation_id = ? ORDER BY id
                        """, conversationId),
                "links", jdbc.queryForList("""
                        SELECT * FROM conversation_session_links WHERE conversation_id = ? ORDER BY session_security_id
                        """, conversationId));
    }

    private void assertPendingReceipt() throws Exception {
        var pending = mockMvc.perform(endRequest())
                .andExpect(status().isAccepted())
                .andExpect(header().string("Retry-After", "1"));
        assertReceipt(pending, Map.of("conversationId", conversationId.toString(), "status", "CLOSING"));
    }

    private MockHttpServletRequestBuilder endRequest() {
        return request(session, childId, conversationId);
    }

    private MockHttpServletRequestBuilder request(Cookie browser, Object child, Object conversation) {
        return post(PATH, child, conversation).cookie(browser, csrf).header("X-XSRF-TOKEN", token);
    }

    private void assertFinalReceipt(String endedAt, String summaryStatus) throws Exception {
        var ended = mockMvc.perform(endRequest())
                .andExpect(status().isOk())
                .andExpect(header().doesNotExist("Retry-After"));
        assertReceipt(ended, Map.of("conversationId", conversationId.toString(), "status", "ENDED",
                "endedAt", endedAt, "summaryStatus", summaryStatus));
    }

    private void assertReceipt(ResultActions result, Map<String, String> expected) throws Exception {
        var response = result.andExpect(handler().handlerType(ConversationController.class))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andReturn().getResponse();
        assertThat(response.getHeader("Location")).isNull();
        assertThat(response.getHeader("Cache-Control")).contains("no-store");
        assertThat(response.getHeader("X-Request-ID")).isNotBlank();

        // 루트와 data 전체를 비교해 추가 필드, null 노출, 뒤에 덧붙은 응답을 모두 거부한다.
        Map<String, Object> envelope = json.readerFor(Map.class)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readValue(response.getContentAsByteArray());
        assertThat(envelope).isEqualTo(Map.of("data", expected));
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
