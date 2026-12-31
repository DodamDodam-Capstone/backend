package com.dodamdodam.backend.guardian.application;

import com.dodamdodam.backend.TestcontainersConfiguration;
import com.dodamdodam.backend.auth.application.PasswordResetService;
import com.dodamdodam.backend.auth.dto.PasswordResetRequest;
import com.dodamdodam.backend.auth.infrastructure.SmtpEmailVerificationSender;
import com.dodamdodam.backend.auth.session.SessionSecurityRepository;
import com.jayway.jsonpath.JsonPath;
import jakarta.servlet.http.Cookie;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockCookie;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.session.Session;
import org.springframework.session.jdbc.JdbcIndexedSessionRepository;
import org.springframework.session.web.http.CookieSerializer;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@Import(TestcontainersConfiguration.class)
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"spring.session.jdbc.cleanup-cron=-",
                "logging.level.org.springframework.web.servlet.mvc.method.annotation.RequestResponseBodyMethodProcessor=DEBUG"})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Timeout(30)
class GuardianPinResetHttpTests {
    private static final String RESET = "/api/v1/guardian/pin/reset";
    private static final String EMAIL = "/api/v1/auth/email-verifications";
    private static final String DENIED = "PIN_RESET_AUTHORIZATION_REQUIRED";
    private static final String BODY = "{\"newPin\":\"0012\",\"verificationToken\":\"%s\"}";

    @LocalServerPort private int port;
    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private JdbcIndexedSessionRepository sessions;
    @Autowired private CookieSerializer cookies;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private SessionSecurityRepository security;
    @Autowired private PasswordResetService passwords;
    @Autowired private PasswordEncoder passwordEncoder;
    @MockitoBean private SmtpEmailVerificationSender mail;
    @MockitoSpyBean private GuardianPinHasher pins;

    private final UUID account = UUID.randomUUID();
    private Login owner;
    private String oldHash;
    private Cookie csrfCookie;
    private String csrfToken;

    @BeforeEach
    void prepare() throws Exception {
        jdbc.update("DELETE FROM SPRING_SESSION");
        jdbc.update("DELETE FROM conversation_session_links");
        jdbc.update("DELETE FROM conversations");
        jdbc.update("DELETE FROM children");
        jdbc.update("DELETE FROM email_verifications");
        jdbc.update("DELETE FROM auth_rate_limits");
        jdbc.update("DELETE FROM guardian_pins");
        jdbc.update("DELETE FROM session_security");
        jdbc.update("DELETE FROM accounts");

        oldHash = pins.encode("9876");
        owner = createAccount(account);
        var response = mvc.perform(get("/api/v1/auth/csrf")).andExpect(status().isOk()).andReturn().getResponse();
        csrfCookie = response.getCookie("XSRF-TOKEN");
        csrfToken = JsonPath.read(response.getContentAsString(), "$.token");
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void resetUsesCurrentEmailWithoutPasswordAndRequiresNewUnlock(CapturedOutput output) throws Exception {
        var proof = issue(owner, "PIN_RESET");
        reset(owner, proof).andExpect(status().isNoContent()).andExpect(content().string(""));

        // 실패 메시지에도 캡처한 로그나 원문 증명을 출력하지 않는다.
        String logs = output.getAll();
        assertThat(logs.contains(proof.token()) || logs.contains(oldHash)
                || logs.contains("\"0012\"") || logs.contains("newPin=0012")).isFalse();
        assertThat(jdbc.queryForObject("SELECT password_hash IS NULL FROM accounts WHERE id=?", Boolean.class, account))
                .isTrue();
        assertThat(jdbc.queryForObject("SELECT pin_version FROM guardian_pins WHERE account_id=?", Long.class, account))
                .isEqualTo(4L);
        assertThat(jdbc.queryForObject("SELECT pin_hash FROM guardian_pins WHERE account_id=?", String.class, account))
                .startsWith("$argon2id$");
        assertProof(proof, true, false);
        assertSignedInAndLocked(owner);
        // 성공 후에는 소비와 버전 불일치가 겹치므로 권한 오류가 우선한다.
        error(reset(owner, proof), 403, DENIED);
        error(unlock(owner, "9876"), 400, "PIN_INVALID");
        unlock(owner, "0012").andExpect(status().isOk());
    }

    @Test
    void resetPreservesFourZerosAtTheBodySizeLimit() throws Exception {
        var proof = issue(owner, "PIN_RESET");
        String body = "{\"newPin\":\"0000\",\"verificationToken\":\"" + proof.token() + "\"}";
        String padded = body + " ".repeat(16384 - body.length());
        mvc.perform(json(RESET, padded).cookie(owner.cookie())).andExpect(status().isNoContent());
        unlock(owner, "0000").andExpect(status().isOk());
    }

    @Test
    void securityChecksCsrfThenLoginBeforeParsing() throws Exception {
        error(mvc.perform(post(RESET).contentType("application/json").content(" ".repeat(16384))), 403, "CSRF_INVALID");
        error(mvc.perform(json(RESET, "{")), 401, "AUTHENTICATION_REQUIRED");
    }

    @Test
    void securityRejectsExhaustedGlobalBudgetBeforeBodyChecks() throws Exception {
        jdbc.update("UPDATE auth_rate_limits SET attempt_count=300 WHERE action='API_IP'");
        var result = error(mvc.perform(post(RESET).contentType("text/plain").content("x")), 429, "RATE_LIMITED");
        assertThat(Long.parseLong(result.andReturn().getResponse().getHeader("Retry-After"))).isPositive();
    }

    @Test
    void transportRejectsOversizeBeforeCsrf() throws Exception {
        error(mvc.perform(post(RESET).contentType("application/json").content(" ".repeat(16385))),
                413, "REQUEST_TOO_LARGE");
    }

    @Test
    void transportRejectsNonJsonBeforeCsrf() throws Exception {
        error(mvc.perform(post(RESET).contentType("text/plain").content("{}")), 415, "UNSUPPORTED_MEDIA_TYPE");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "", "{",
            "{\"verificationToken\":\"%s\"}", "{\"newPin\":1234,\"verificationToken\":\"%s\"}",
            "{\"newPin\":null,\"verificationToken\":\"%s\"}", "{\"newPin\":\"１２３４\",\"verificationToken\":\"%s\"}",
            "{\"newPin\":\"1234\\n\",\"verificationToken\":\"%s\"}", "{\"newPin\":\"123\",\"verificationToken\":\"%s\"}",
            "{\"newPin\":\"01234\",\"verificationToken\":\"%s\"}", "{\"newPin\":\"0012\"}",
            "{\"newPin\":\"0012\",\"verificationToken\":null}", "{\"newPin\":\"0012\",\"verificationToken\":\"bad\"}",
            "{\"newPin\":\"0012\",\"verificationToken\":\"%s\",\"pin\":\"9876\"}",
            "{\"newPin\":\"0012\",\"newPin\":\"0012\",\"verificationToken\":\"%s\"}", BODY + "{}"
    })
    void invalidInputDoesNotSpendTheToken(String body) throws Exception {
        var proof = issue(owner, "PIN_RESET");
        error(mvc.perform(json(RESET, body.formatted(proof.token())).cookie(owner.cookie())), 400, "VALIDATION_FAILED");
        assertUnchanged(proof);
    }

    @Test
    void invalidInputRejectsMalformedUtf8BeforePinValidation() throws Exception {
        var proof = issue(owner, "PIN_RESET");
        byte[] body = BODY.formatted(proof.token()).getBytes(StandardCharsets.UTF_8);
        // 잘못된 바이트를 대체 문자로 바꾸면 body 대신 newPin 오류가 된다.
        body[BODY.indexOf("0012")] = (byte) 0xff;
        error(mvc.perform(json(RESET, "").content(body).cookie(owner.cookie())), 400, "VALIDATION_FAILED")
                .andExpect(jsonPath("$.error.fields[0].field").value("body"));
        assertUnchanged(proof);
    }

    @Test
    void missingPinRejectsResetCodeIssuance() throws Exception {
        jdbc.update("DELETE FROM guardian_pins WHERE account_id=?", account);
        error(mvc.perform(json(EMAIL, "{\"purpose\":\"PIN_RESET\"}").cookie(owner.cookie())), 409, "PIN_NOT_SET");
    }

    @Test
    void missingPinRejectsFinalResetWithoutCreatingOne() throws Exception {
        var proof = issue(owner, "PIN_RESET");
        jdbc.update("DELETE FROM guardian_pins WHERE account_id=?", account);
        error(reset(owner, proof), 409, "PIN_NOT_SET");
        assertProof(proof, false, false);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM guardian_pins", Long.class)).isZero();
    }

    @Test
    void invalidInputPrecedesMissingPin() throws Exception {
        jdbc.update("DELETE FROM guardian_pins WHERE account_id=?", account);
        error(mvc.perform(json(RESET, "{\"newPin\":\"0012\"}").cookie(owner.cookie())), 400, "VALIDATION_FAILED")
                .andExpect(jsonPath("$.error.fields[0].field").value("verificationToken"));
    }

    @Test
    void wrongProofRejectsUnknownChallenge() throws Exception {
        String unknown = UUID.randomUUID() + "." + "A".repeat(43);
        error(mvc.perform(json(RESET, BODY.formatted(unknown)).cookie(owner.cookie())), 400, "VERIFICATION_INVALID");
        assertOldPin();
    }

    @Test
    void wrongProofRejectsSetupTokenEvenInTheSameSession() throws Exception {
        var setup = setupProofBeforePinExists();
        error(reset(owner, setup), 400, "VERIFICATION_INVALID");
        assertUnchanged(setup);
    }

    @Test
    void wrongProofDistinguishesInvalidSecretFromInvalidShape() throws Exception {
        var proof = issue(owner, "PIN_RESET");
        String token = proof.token();
        String wrong = token.substring(0, 37) + (token.charAt(37) == 'A' ? "B" : "A") + token.substring(38);
        error(mvc.perform(json(RESET, BODY.formatted(wrong)).cookie(owner.cookie())), 400, "VERIFICATION_INVALID");
        assertUnchanged(proof);
    }

    @ParameterizedTest
    @ValueSource(strings = {"otherAccount", "otherSession", "email", "generation", "version", "revoked"})
    void bindingFailurePrecedesExpiry(String change) throws Exception {
        var proof = issue(owner, "PIN_RESET");
        var caller = owner;
        switch (change) {
            case "otherAccount" -> caller = createAccount(UUID.randomUUID());
            case "otherSession" -> caller = login(account);
            case "email" -> jdbc.update("UPDATE accounts SET email='new@example.invalid' WHERE id=?", account);
            case "generation" -> jdbc.update("UPDATE session_security SET setup_generation=setup_generation+1 WHERE id=?",
                    owner.context());
            case "version" -> jdbc.update("UPDATE guardian_pins SET pin_version=pin_version+1 WHERE account_id=?", account);
            case "revoked" -> jdbc.update("UPDATE email_verifications SET invalidated_at=clock_timestamp() WHERE id=?",
                    proof.id());
            default -> throw new AssertionError(change);
        }
        // 유효할 때도 거부해야 하며, 만료 후에 오류가 400으로 바뀌어서도 안 된다.
        error(reset(caller, proof), 403, DENIED);
        expire(proof);
        error(reset(caller, proof), 403, DENIED);
        assertProof(proof, false, change.equals("revoked"));
        assertThat(jdbc.queryForObject("SELECT pin_hash=? FROM guardian_pins WHERE account_id=?",
                Boolean.class, oldHash, account)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void inactiveProofWithCurrentBindingIsInvalid(boolean consumed) throws Exception {
        var proof = issue(owner, "PIN_RESET");
        if (consumed) {
            jdbc.update("UPDATE email_verifications SET token_consumed_at=clock_timestamp() WHERE id=?", proof.id());
        } else {
            expire(proof);
        }
        error(reset(owner, proof), 400, "VERIFICATION_INVALID");
        assertProof(proof, consumed, false);
        assertOldPin();
    }

    @Test
    void resetInvalidatesOnlyPendingPinProofsOfThisAccount() throws Exception {
        var setup = setupProofBeforePinExists();
        var winner = issue(owner, "PIN_RESET");
        var sibling = issue(login(account), "PIN_RESET");
        var pending = requestCode(login(account), "PIN_RESET");
        var unrelated = issue(createAccount(UUID.randomUUID()), "PIN_RESET");
        var password = issue(owner, "RESET_PASSWORD");

        reset(owner, winner).andExpect(status().isNoContent());
        assertProof(winner, true, false);
        assertProof(sibling, false, true);
        assertProof(setup, false, true);
        assertThat(jdbc.queryForObject("""
                SELECT invalidated_at IS NOT NULL AND verified_at IS NULL FROM email_verifications WHERE id=?
                """, Boolean.class, pending)).isTrue();
        assertProof(unrelated, false, false);
        assertProof(password, false, false);
    }

    @Test
    void resetRevokesBothGuardianGrantsButKeepsLoginsAndActiveLink() throws Exception {
        var other = login(account);
        var child = UUID.randomUUID();
        var conversation = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO children(id,account_id,name,nickname,birth_date,gender,character_id)
                VALUES (?,?,'가나','별이','2020-05-12','FEMALE','test-character')
                """, child, account);
        jdbc.update("""
                INSERT INTO conversations(id,child_id,client_request_id,service_date,scheduled_end_at,started_at,status,summary_status)
                SELECT ?,?,?,day,(day+1)::timestamp AT TIME ZONE 'Asia/Seoul',
                    (day+time '08:00') AT TIME ZONE 'Asia/Seoul','ACTIVE','NOT_STARTED'
                FROM (SELECT (clock_timestamp() AT TIME ZONE 'Asia/Seoul')::date AS day) d
                """, conversation, child, UUID.randomUUID());
        jdbc.update("""
                INSERT INTO conversation_session_links(session_security_id,conversation_id,bound_at)
                SELECT ?,id,started_at FROM conversations WHERE id=?
                """, owner.context(), conversation);
        String path = "/api/v1/children/" + child + "/conversations";
        for (var user : List.of(owner, other)) {
            unlock(user, "9876").andExpect(status().isOk());
            mvc.perform(get(path).cookie(user.cookie())).andExpect(status().isOk());
        }

        reset(owner, issue(owner, "PIN_RESET")).andExpect(status().isNoContent());
        for (var user : List.of(owner, other)) {
            assertSignedInAndLocked(user);
            error(mvc.perform(get(path).cookie(user.cookie())), 403, "GUARDIAN_UNLOCK_REQUIRED");
        }
        assertThat(jdbc.queryForObject("""
                SELECT c.status='ACTIVE' AND l.bound_at=c.started_at AND l.end_recovery_until IS NULL
                FROM conversation_session_links l JOIN conversations c ON c.id=l.conversation_id
                WHERE l.session_security_id=? AND c.id=?
                """, Boolean.class, owner.context(), conversation)).isTrue();
        unlock(owner, "0012").andExpect(status().isOk());
        mvc.perform(get(path).cookie(owner.cookie())).andExpect(status().isOk());
        error(mvc.perform(get(path).cookie(other.cookie())), 403, "GUARDIAN_UNLOCK_REQUIRED");
    }

    @Test
    void blockedAccountMayResetButCannotClearFailuresOrUnlockBudgets() throws Exception {
        for (int i = 0; i < 4; i++) {
            error(unlock(owner, "1111"), 400, "PIN_INVALID");
        }
        error(unlock(owner, "1111"), 429, "RATE_LIMITED");
        var proof = issue(owner, "PIN_RESET");
        String history = """
                SELECT action, attempt_count, failure_times::text, blocked_until, expires_at
                FROM auth_rate_limits WHERE action IN ('PIN_FAILURE_ACCOUNT','PIN_UNLOCK_ACCOUNT','PIN_UNLOCK_IP')
                ORDER BY action
                """;
        var before = jdbc.queryForList(history);
        assertThat(before).hasSize(3);
        reset(owner, proof).andExpect(status().isNoContent());
        assertThat(jdbc.queryForList(history)).isEqualTo(before);
        error(unlock(owner, "0012"), 429, "RATE_LIMITED");
    }

    @Test
    void concurrentUseOfOneProofChangesTheVersionOnlyOnce() throws Exception {
        var proof = issue(owner, "PIN_RESET");
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = workers.submit(() -> reset(owner, proof));
            var second = workers.submit(() -> reset(owner, proof));
            var a = first.get(10, TimeUnit.SECONDS);
            var b = second.get(10, TimeUnit.SECONDS);
            boolean firstWon = a.andReturn().getResponse().getStatus() == 204;
            (firstWon ? a : b).andExpect(status().isNoContent());
            error(firstWon ? b : a, 403, DENIED);
        }
        assertProof(proof, true, false);
        assertThat(jdbc.queryForObject("SELECT pin_version FROM guardian_pins WHERE account_id=?", Long.class, account))
                .isEqualTo(4L);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void waitingResetRechecksGuardianLockOrPasswordChange(boolean passwordChange) throws Exception {
        var proof = issue(owner, "PIN_RESET");
        if (passwordChange) {
            jdbc.update("UPDATE accounts SET password_hash=? WHERE id=?",
                    passwordEncoder.encode("synthetic previous password"), account);
        }
        var password = passwordChange ? issue(owner, "RESET_PASSWORD") : null;
        var response = resetWhileBlocked(proof, () -> {
            if (passwordChange) {
                passwords.reset(new PasswordResetRequest(password.token(), "synthetic replacement password"));
            } else {
                security.lockGuardian(account, owner.context());
            }
        }, false);

        if (passwordChange) {
            error(response, 401, "AUTHENTICATION_REQUIRED");
        } else {
            error(response, 403, DENIED);
        }
        assertOldPin();
        assertProof(proof, false, true);
    }

    @Test
    void waitingForAnotherProofCannotExtendThePresentedToken() throws Exception {
        var proof = issue(owner, "PIN_RESET");
        var sibling = requestCode(login(account), "PIN_RESET");
        jdbc.update("UPDATE email_verifications SET token_expires_at=clock_timestamp()+interval '4 seconds' WHERE id=?",
                proof.id());
        var response = resetWhileBlocked(proof, () -> jdbc.queryForObject(
                "SELECT id FROM email_verifications WHERE id=? FOR UPDATE", UUID.class, sibling), true);
        error(response, 400, "VERIFICATION_INVALID");
        assertUnchanged(proof);
        assertThat(jdbc.queryForObject("SELECT invalidated_at IS NULL FROM email_verifications WHERE id=?",
                Boolean.class, sibling)).isTrue();
    }

    @ParameterizedTest(name = "{0} 잠금 대기 중 Spring Session {1}")
    @CsvSource({"PROOF, DELETED", "PROOF, EXPIRED", "PIN_WRITE, DELETED", "PIN_WRITE, EXPIRED"})
    void waitingResetRollsBackWhenStoredSessionIsLost(String waitPoint, String state) throws Exception {
        var proof = issue(owner, "PIN_RESET");
        var other = login(account);
        var sibling = issue(other, "PIN_RESET");
        boolean pinWrite = waitPoint.equals("PIN_WRITE");
        try (var client = HttpClient.newHttpClient()) {
            var request = httpPost(owner, RESET, BODY.formatted(proof.token()));
            var pending = new TransactionTemplate(transactions).execute(tx -> {
                if (pinWrite) {
                    // SELECT FOR UPDATE는 통과시키고 세션 재검증 이후의 PIN 쓰기만 막는다.
                    jdbc.execute("LOCK TABLE guardian_pins IN SHARE MODE");
                } else {
                    jdbc.queryForObject("SELECT id FROM email_verifications WHERE id=? FOR UPDATE", UUID.class, proof.id());
                }
                var response = client.sendAsync(request, HttpResponse.BodyHandlers.ofString());
                assertThat(waitingForLock(response, pinWrite)).as("%s 잠금 대기 확인", waitPoint).isTrue();
                // 업무 문맥은 유지하고, 요청이 이미 읽은 Spring 세션만 무효화한다.
                if (state.equals("DELETED")) {
                    sessions.deleteById(owner.sessionId());
                } else {
                    long accessed = Instant.now().minusSeconds(60).toEpochMilli();
                    assertThat(jdbc.update("""
                            UPDATE SPRING_SESSION SET MAX_INACTIVE_INTERVAL=1, LAST_ACCESS_TIME=?, EXPIRY_TIME=?
                            WHERE SESSION_ID=?
                            """, accessed, accessed + 1_000, owner.sessionId())).isOne();
                }
                return response;
            });
            var response = pending.get(10, TimeUnit.SECONDS);
            assertThat(response.statusCode()).isEqualTo(401);
            assertThat(JsonPath.<String>read(response.body(), "$.error.code")).isEqualTo("AUTHENTICATION_REQUIRED");
            assertThat(security.isCurrentContext(account, owner.context())).isTrue();
            // 응답 필터만 401을 반환하고 재설정은 커밋되는 경우까지 잡는다.
            assertAll(this::assertOldPin, () -> assertProof(proof, false, false),
                    () -> assertProof(sibling, false, false));

            var unlock = "/api/v1/guardian/unlock";
            var rejected = client.send(httpPost(other, unlock, "{\"pin\":\"0012\"}"),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(rejected.statusCode()).isEqualTo(400);
            assertThat(JsonPath.<String>read(rejected.body(), "$.error.code")).isEqualTo("PIN_INVALID");
            assertThat(client.send(httpPost(other, unlock, "{\"pin\":\"9876\"}"),
                    HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(200);
        }
    }

    private HttpRequest httpPost(Login login, String path, String body) {
        var cookie = login.cookie();
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Cookie", cookie.getName() + "=" + cookie.getValue() + "; "
                        + csrfCookie.getName() + "=" + csrfCookie.getValue())
                .header("X-XSRF-TOKEN", csrfToken).header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(15)).POST(HttpRequest.BodyPublishers.ofString(body)).build();
    }

    // 지연 시간 추측 대신 다른 트랜잭션이 실제로 이 잠금을 기다리는지 PostgreSQL에서 확인한다.
    private boolean waitingForLock(Future<?> request, boolean pinWrite) {
        int blocker = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
        await().atMost(Duration.ofSeconds(8)).until(() -> request.isDone() || jdbc.queryForObject("""
                SELECT EXISTS (SELECT FROM pg_locks
                    WHERE NOT granted AND ? = ANY(pg_blocking_pids(pid))
                      AND (NOT ? OR (relation='guardian_pins'::regclass AND mode='RowExclusiveLock')))
                """, Boolean.class, blocker, pinWrite));
        return !request.isDone();
    }

    private ResultActions resetWhileBlocked(Proof proof, Runnable holdLock, boolean waitForExpiry) throws Exception {
        var request = new FutureTask<>(() -> reset(owner, proof));
        var waited = new TransactionTemplate(transactions).execute(tx -> {
            holdLock.run();
            Thread.startVirtualThread(request);
            if (!waitingForLock(request, false)) {
                return false;
            }
            if (waitForExpiry) {
                await().atMost(Duration.ofSeconds(8)).until(() -> jdbc.queryForObject("""
                        SELECT clock_timestamp() >= token_expires_at FROM email_verifications WHERE id=?
                        """, Boolean.class, proof.id()));
            }
            return true;
        });
        var result = request.get(10, TimeUnit.SECONDS);
        assertThat(waited).as("재설정 요청이 DB 잠금을 기다려야 함 (HTTP %s)", result.andReturn().getResponse().getStatus())
                .isTrue();
        return result;
    }

    @ParameterizedTest
    @ValueSource(strings = {"hash", "invalidation"})
    void rollbackKeepsOldPinAndBothProofsForRetry(String failure) throws Exception {
        var proof = issue(owner, "PIN_RESET");
        var sibling = issue(login(account), "PIN_RESET");
        boolean hashFailure = failure.equals("hash");
        if (hashFailure) {
            doThrow(new IllegalStateException("synthetic encoder failure")).when(pins).encode("0012");
        } else {
            // 마지막 증명 폐기에서만 DB 쓰기를 실패시켜 그 앞의 변경까지 롤백되는지 확인한다.
            jdbc.execute("ALTER TABLE email_verifications ADD CONSTRAINT test_reset_rollback CHECK (invalidated_at IS NULL) NOT VALID");
        }
        try {
            var response = error(reset(owner, proof), 503, "AUTH_STATE_UNAVAILABLE").andReturn().getResponse();
            assertThat(response.getContentAsString()).doesNotContain("synthetic encoder failure", proof.token(), oldHash, "\"0012\"");
            assertUnchanged(proof);
            assertProof(sibling, false, false);
        } finally {
            if (hashFailure) {
                doCallRealMethod().when(pins).encode("0012");
            } else {
                jdbc.execute("ALTER TABLE email_verifications DROP CONSTRAINT test_reset_rollback");
            }
        }
        reset(owner, proof).andExpect(status().isNoContent());
        assertProof(proof, true, false);
        assertProof(sibling, false, true);
    }

    private void expire(Proof proof) {
        jdbc.update("""
                UPDATE email_verifications SET verified_at=created_at, token_expires_at=clock_timestamp() WHERE id=?
                """, proof.id());
    }

    private Proof setupProofBeforePinExists() throws Exception {
        // 현재 계정·문맥에 속하는 정상 최초 설정 토큰을 확보해 목적만 다른 경우를 만든다.
        jdbc.update("DELETE FROM guardian_pins WHERE account_id=?", account);
        var setup = issue(owner, "PIN_SETUP");
        jdbc.update("INSERT INTO guardian_pins(account_id,pin_hash,pin_version) VALUES (?,?,3)", account, oldHash);
        return setup;
    }

    private Login createAccount(UUID id) {
        jdbc.update("INSERT INTO accounts(id,email) VALUES (?,?)", id, id + "@example.invalid");
        jdbc.update("INSERT INTO guardian_pins(account_id,pin_hash,pin_version) VALUES (?,?,3)", id, oldHash);
        return login(id);
    }

    // 외부 로그인 공급자 없이도 실제 JDBC 세션과 보안 문맥 양쪽의 유효성을 검사한다.
    private Login login(UUID id) {
        var context = UUID.randomUUID();
        jdbc.update("INSERT INTO session_security(id,account_id,session_version) VALUES (?,?,0)", context, id);
        Session session = sessions.createSession();
        session.setMaxInactiveInterval(Duration.ofSeconds(-1));
        var security = SecurityContextHolder.createEmptyContext();
        security.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(id.toString(), null,
                List.of(new SimpleGrantedAuthority("ROLE_USER"))));
        session.setAttribute("accountId", id);
        session.setAttribute("securityContextId", context);
        session.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY, security);
        var response = new MockHttpServletResponse();
        cookies.writeCookieValue(new CookieSerializer.CookieValue(new MockHttpServletRequest(), response, session.getId()));
        return new Login(id, context, session.getId(), MockCookie.parse(response.getHeader("Set-Cookie")));
    }

    private UUID requestCode(Login login, String purpose) throws Exception {
        String email = login.account() + "@example.invalid";
        String body = purpose.equals("RESET_PASSWORD")
                ? "{\"purpose\":\"RESET_PASSWORD\",\"email\":\"" + email + "\"}"
                : "{\"purpose\":\"" + purpose + "\"}";
        var sent = mvc.perform(json(EMAIL, body).cookie(login.cookie())).andExpect(status().isOk())
                .andReturn().getResponse();
        return UUID.fromString(JsonPath.read(sent.getContentAsString(), "$.data.challengeId"));
    }

    // SMTP로 나갈 번호만 받아 실제 검증 API가 반환한 토큰을 사용한다.
    private Proof issue(Login login, String purpose) throws Exception {
        var id = requestCode(login, purpose);
        String email = login.account() + "@example.invalid";
        var code = ArgumentCaptor.forClass(String.class);
        verify(mail, atLeastOnce()).send(eq(email), code.capture(), eq(true));
        var checked = mvc.perform(json(EMAIL + "/verify",
                "{\"challengeId\":\"" + id + "\",\"code\":\"" + code.getValue() + "\"}").cookie(login.cookie()))
                .andExpect(status().isOk()).andReturn().getResponse();
        return new Proof(id, JsonPath.read(checked.getContentAsString(), "$.data.verificationToken"));
    }

    private MockHttpServletRequestBuilder json(String path, String body) {
        return post(path).contentType("application/json").content(body).cookie(csrfCookie).header("X-XSRF-TOKEN", csrfToken);
    }

    private ResultActions reset(Login login, Proof proof) throws Exception {
        return mvc.perform(json(RESET, BODY.formatted(proof.token())).cookie(login.cookie()));
    }

    private ResultActions unlock(Login login, String pin) throws Exception {
        return mvc.perform(json("/api/v1/guardian/unlock", "{\"pin\":\"" + pin + "\"}").cookie(login.cookie()));
    }

    private ResultActions error(ResultActions call, int expected, String code) throws Exception {
        return call.andExpect(status().is(expected)).andExpect(jsonPath("$.error.code").value(code))
                .andExpect(jsonPath("$.data").doesNotHaveJsonPath());
    }

    private void assertSignedInAndLocked(Login login) throws Exception {
        mvc.perform(get("/api/v1/auth/me").cookie(login.cookie())).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.accountId").value(login.account().toString()))
                .andExpect(jsonPath("$.data.hasPin").value(true))
                .andExpect(jsonPath("$.data.guardianUnlockedUntil").value(org.hamcrest.Matchers.nullValue()));
    }

    private void assertProof(Proof proof, boolean consumed, boolean invalidated) {
        assertThat(jdbc.queryForMap("""
                SELECT token_consumed_at IS NOT NULL AS consumed, invalidated_at IS NOT NULL AS invalidated
                FROM email_verifications WHERE id=?
                """, proof.id())).containsEntry("consumed", consumed).containsEntry("invalidated", invalidated);
    }

    private void assertUnchanged(Proof proof) {
        assertOldPin();
        assertProof(proof, false, false);
    }

    private void assertOldPin() {
        assertThat(jdbc.queryForObject("SELECT pin_hash=? AND pin_version=3 FROM guardian_pins WHERE account_id=?",
                Boolean.class, oldHash, account)).isTrue();
    }

    private record Login(UUID account, UUID context, String sessionId, Cookie cookie) { }
    private record Proof(UUID id, String token) { }
}
