package com.dodamdodam.backend.conversation.application;

import com.dodamdodam.backend.TestcontainersConfiguration;
import com.dodamdodam.backend.auth.session.AuthStateUnavailableException;
import com.dodamdodam.backend.auth.session.AuthenticatedSession;
import com.dodamdodam.backend.auth.session.AuthenticatedSessionService;
import com.dodamdodam.backend.auth.session.SessionSecurityRepository;
import com.dodamdodam.backend.child.exception.ChildException;
import com.dodamdodam.backend.conversation.domain.ConversationStatus;
import com.dodamdodam.backend.conversation.domain.SummaryStatus;
import com.dodamdodam.backend.conversation.domain.TextVisibility;
import com.dodamdodam.backend.conversation.dto.EndConversationResult.EndPendingReceipt;
import com.dodamdodam.backend.conversation.dto.EndConversationResult.EndReceipt;
import com.dodamdodam.backend.conversation.dto.StartConversationRequest;
import com.dodamdodam.backend.conversation.exception.ConversationException;
import com.dodamdodam.backend.conversation.infrastructure.ConversationRepository;
import com.dodamdodam.backend.conversation.infrastructure.ConversationTurnRepository;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.InsufficientAuthenticationException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.session.Session;
import org.springframework.session.jdbc.JdbcIndexedSessionRepository;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;

@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = "spring.session.jdbc.cleanup-cron=-")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ConversationEndServiceTests {

    private static final OffsetDateTime START = OffsetDateTime.parse("2026-10-03T09:00:00+09:00");
    private static final OffsetDateTime REQUESTED = START.plusSeconds(2);
    private static final OffsetDateTime DEADLINE = START.plusSeconds(31);
    private static final OffsetDateTime RECOVERY_END = REQUESTED.plusSeconds(600);

    @Autowired private JdbcTemplate jdbc;
    @Autowired private TransactionTemplate transaction;
    @Autowired private JdbcIndexedSessionRepository sessions;
    @Autowired private SessionSecurityRepository security;
    @Autowired private ConversationService creation;
    @Autowired private ConversationResumeService resumeService;
    @Autowired private ConversationClosureCoordinator coordinator;
    @Autowired private ConversationEndService service;
    @Autowired private TurnAcceptanceService acceptance;
    @Autowired private TurnResultService results;
    @MockitoSpyBean private ConversationTurnRepository turns;
    @MockitoSpyBean private ConversationRepository repository;

    private AuthenticatedSession login;
    private String sessionId;
    private UUID childId;
    private UUID conversationId;

    @BeforeEach
    void prepare() {
        // 실제 로그인 세션은 현재 시각으로 유지하고 대화 시작과 종료 요청 시각만 분리한다.
        childId = UUID.randomUUID();
        login = createOwner(childId);
        sessionId = storeSession(login);
        doReturn(START).when(repository).currentTime();
        conversationId = creation.create(login, childId, new StartConversationRequest(UUID.randomUUID()))
                .result().conversationId();
        doReturn(REQUESTED).when(repository).currentTime();
    }

    @Test
    void endsEmptyConversationImmediately() {
        var result = service.end(login, childId, conversationId, sessionId);

        assertThat(result).isInstanceOfSatisfying(EndReceipt.class,
                receipt -> assertEnded(receipt, REQUESTED, REQUESTED));
    }

    @Test
    void keepsPendingUntilOriginalDeadline() {
        var turnId = insertProcessingTurn();

        // 최초 요청과 원래 기한 1µs 전의 재요청 모두 발화를 만료시키거나 기한을 연장하면 안 된다.
        assertPending(turnId);
        doReturn(DEADLINE.minusNanos(1_000)).when(repository).currentTime();
        assertPending(turnId);

        doReturn(DEADLINE).when(repository).currentTime();
        var result = service.end(login, childId, conversationId, sessionId);
        assertThat(result).isInstanceOfSatisfying(EndReceipt.class,
                receipt -> assertEnded(receipt, REQUESTED, DEADLINE));
        assertThat(jdbc.queryForMap("SELECT status, error_code FROM conversation_turns WHERE id = ?", turnId))
                .containsEntry("status", "FAILED").containsEntry("error_code", "AI_TIMEOUT");
    }

    @Test
    void rejectsUnlinkedLoginBeforeStartingClosure() {
        insertProcessingTurn();
        var unlinked = security.createLoginContext(login.accountId(), null);
        // 마감이 지난 발화도 미연결 요청이 정리하거나 종료하면 안 된다.
        doReturn(DEADLINE).when(repository).currentTime();
        assertSessionRequired(unlinked, storeSession(unlinked));
    }

    @ParameterizedTest(name = "다른 계정이 자신의 아이 ID를 사용함 = {0}")
    @ValueSource(booleans = {false, true})
    void rejectsForeignChildOrMismatchedConversation(boolean ownChild) {
        var otherChildId = UUID.randomUUID();
        var other = createOwner(otherChildId);
        var otherSessionId = storeSession(other);
        // 대상 아이의 소유권 실패와 소유한 아이에 다른 대화를 조합한 경우를 구분해 검사한다.
        var requestedChild = ownChild ? otherChildId : childId;
        var before = snapshot();

        var failure = assertThrows(ChildException.class,
                () -> service.end(other, requestedChild, conversationId, otherSessionId));

        assertThat(failure.code()).isEqualTo("RESOURCE_NOT_FOUND");
        assertThat(snapshot()).isEqualTo(before);
    }

    @ParameterizedTest(name = "{0}, 종료 경계에서 연결 시각 차이 {1}µs")
    @CsvSource({"CLOSING, 0", "CLOSING, 1", "ENDED, 0", "ENDED, 1"})
    void rejectsIneligibleEndWithoutMutation(String status, long micros) {
        if (status.equals("CLOSING")) {
            insertProcessingTurn();
        }
        requestClosure(status);
        // ENDED에서는 기존 복구 기한을 남겨 연결 시각 검사가 빠져도 통과하는 오류를 잡는다.
        assertThat(jdbc.update("""
                UPDATE conversation_session_links SET bound_at = ?
                WHERE session_security_id = ? AND conversation_id = ?
                """, REQUESTED.plusNanos(micros * 1_000), login.securityContextId(), conversationId)).isOne();
        doReturn(REQUESTED.plusSeconds(1)).when(repository).currentTime();

        assertSessionRequired(login, sessionId);
    }

    @Test
    void rejectsNewLoginAfterEnd() {
        requestClosure("ENDED");
        var fresh = security.createLoginContext(login.accountId(), null);

        assertSessionRequired(fresh, storeSession(fresh));
    }

    @Test
    void rejectsMissingRecoveryEvenWithinTenMinutes() {
        requestClosure("ENDED");
        assertThat(jdbc.update("""
                UPDATE conversation_session_links SET end_recovery_until = NULL
                WHERE session_security_id = ? AND conversation_id = ? AND end_recovery_until IS NOT NULL
                """, login.securityContextId(), conversationId)).isOne();

        assertSessionRequired(login, sessionId);
    }

    @ParameterizedTest(name = "복구 기한에서 {0}µs 경과")
    @ValueSource(longs = {0, 1})
    void rejectsAtOrAfterRecoveryDeadline(long micros) {
        requestClosure("ENDED");
        assertThat(recoveryUntil(login)).isAtSameInstantAs(RECOVERY_END);
        doReturn(RECOVERY_END.plusNanos(micros * 1_000)).when(repository).currentTime();

        assertSessionRequired(login, sessionId);
    }

    @Test
    void allowsEveryEligibleLogin() {
        var second = security.createLoginContext(login.accountId(), null);
        var secondId = storeSession(second);
        // 두 번째 로그인은 최초 종료 경계 직전의 마지막 유효 시각에 연결한다.
        doReturn(REQUESTED.minusNanos(1_000)).when(repository).currentTime();
        resumeService.resume(second, childId, conversationId, secondId);
        doReturn(REQUESTED).when(repository).currentTime();

        var first = service.end(login, childId, conversationId, sessionId);
        assertThat(first).isInstanceOfSatisfying(EndReceipt.class,
                receipt -> assertEnded(receipt, REQUESTED, REQUESTED));
        assertThat(recoveryUntil(second)).isAtSameInstantAs(RECOVERY_END);
        var ended = snapshot();

        doReturn(RECOVERY_END.minusNanos(1_000)).when(repository).currentTime();
        assertThat(service.end(second, childId, conversationId, secondId)).isEqualTo(first);
        assertThat(service.end(login, childId, conversationId, sessionId)).isEqualTo(first);
        assertThat(snapshot()).isEqualTo(ended);

        doReturn(RECOVERY_END).when(repository).currentTime();
        assertSessionRequired(login, sessionId);
        assertSessionRequired(second, secondId);
    }

    @ParameterizedTest(name = "{0} 잠금 대기 중 {1}")
    @CsvSource({
            "MISSING_CHILD, DELETED", "MISSING_CHILD, STORE_FAILED",
            "MISSING_CONVERSATION, DELETED", "MISSING_CONVERSATION, STORE_FAILED",
            "CONVERSATION, DELETED", "CONVERSATION, STORE_FAILED",
            "TURN, DELETED", "TURN, STORE_FAILED",
            "CLOSURE_LINK, DELETED", "CLOSURE_LINK, STORE_FAILED",
            "ENDED_LINK, DELETED", "ENDED_LINK, STORE_FAILED"
    })
    @Timeout(25)
    void rechecksSessionAfterLockWait(String lock, String change) throws Exception {
        if (lock.equals("ENDED_LINK")) {
            // 이미 종료된 대화는 조정기의 전체 연결 잠금 없이 요청자의 연결만 다시 잠근다.
            requestClosure("ENDED");
            // 복구 만료와 겹쳐도 인증 오류가 먼저 반환되어야 한다.
            doReturn(RECOVERY_END).when(repository).currentTime();
        } else {
            insertProcessingTurn();
            doReturn(DEADLINE).when(repository).currentTime();
        }
        var before = snapshot();
        try (var worker = Executors.newSingleThreadExecutor()) {
            var pending = transaction.execute(_ -> {
                lockEndRow(lock);
                var request = worker.submit(() -> switch (lock) {
                    case "MISSING_CHILD" -> service.currentReceipt(login, UUID.randomUUID(), conversationId, sessionId);
                    case "MISSING_CONVERSATION" -> service.end(login, childId, UUID.randomUUID(), sessionId);
                    default -> service.end(login, childId, conversationId, sessionId);
                });
                awaitBlockedEnd();
                // 요청과 다른 DB 연결에서 세션 변경을 커밋하면서 잠금을 해제한다.
                if (change.equals("DELETED")) {
                    assertThat(jdbc.update("DELETE FROM SPRING_SESSION WHERE SESSION_ID = ?", sessionId)).isOne();
                } else {
                    // 테스트 세션의 인증 속성만 손상시켜 실제 저장소 역직렬화 실패를 유도한다.
                    assertThat(jdbc.update("""
                            UPDATE SPRING_SESSION_ATTRIBUTES SET ATTRIBUTE_BYTES = decode('00', 'hex')
                            WHERE SESSION_PRIMARY_ID = (SELECT PRIMARY_ID FROM SPRING_SESSION WHERE SESSION_ID = ?)
                              AND ATTRIBUTE_NAME = 'SPRING_SECURITY_CONTEXT'
                            """, sessionId)).isOne();
                }
                return request;
            });

            var failure = assertThrows(ExecutionException.class, () -> pending.get(10, TimeUnit.SECONDS));
            if (change.equals("DELETED")) {
                assertThat(failure).hasCauseInstanceOf(InsufficientAuthenticationException.class);
                assertThat(jdbc.queryForObject("SELECT count(*) FROM SPRING_SESSION WHERE SESSION_ID = ?",
                        Integer.class, sessionId)).isZero();
            } else {
                assertThat(failure).hasCauseInstanceOf(AuthStateUnavailableException.class);
            }
        }
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    void rollsBackIneligibleFirstEnd() {
        var turnId = insertProcessingTurn();
        var second = security.createLoginContext(login.accountId(), null);
        var secondId = storeSession(second);
        // 발화 만료와 두 번째 연결, 최초 종료 요청의 시각을 일치시킨다.
        doReturn(DEADLINE).when(repository).currentTime();
        resumeService.resume(second, childId, conversationId, secondId);
        assertThat(jdbc.queryForObject("""
                SELECT bound_at FROM conversation_session_links WHERE session_security_id = ? AND conversation_id = ?
                """, OffsetDateTime.class, second.securityContextId(), conversationId)).isAtSameInstantAs(DEADLINE);

        assertSessionRequired(second, secondId);

        // 같은 시각에 기존 연결이 재시도하면 만료·종료·복구 기한 부여가 실제로 가능해야 한다.
        var result = service.end(login, childId, conversationId, sessionId);
        assertThat(result).isInstanceOfSatisfying(EndReceipt.class,
                receipt -> assertEnded(receipt, DEADLINE, DEADLINE));
        assertThat(jdbc.queryForMap("SELECT status, error_code FROM conversation_turns WHERE id = ?", turnId))
                .containsEntry("status", "FAILED").containsEntry("error_code", "AI_TIMEOUT");
        assertThat(recoveryUntil(second)).isNull();
    }

    @Test
    void currentReceiptNeverStartsClosure() {
        var before = snapshot();
        assertThrows(IllegalStateException.class,
                () -> service.currentReceipt(login, childId, conversationId, sessionId));
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    void currentReceiptDoesNotExpireProcessingTurn() {
        insertProcessingTurn();
        requestClosure("CLOSING");
        var before = snapshot();
        doReturn(DEADLINE).when(repository).currentTime();

        assertThat(service.currentReceipt(login, childId, conversationId, sessionId))
                .isEqualTo(new EndPendingReceipt(conversationId, ConversationStatus.CLOSING));
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    void currentReceiptNeverExtendsClosure() {
        var receipt = service.end(login, childId, conversationId, sessionId);
        var before = snapshot();
        doReturn(RECOVERY_END.minusNanos(1_000)).when(repository).currentTime();

        assertThat(service.currentReceipt(login, childId, conversationId, sessionId)).isEqualTo(receipt);
        assertThat(snapshot()).isEqualTo(before);

        doReturn(RECOVERY_END).when(repository).currentTime();
        var failure = assertThrows(ConversationException.class,
                () -> service.currentReceipt(login, childId, conversationId, sessionId));
        assertThat(failure.code()).isEqualTo("CHILD_SESSION_REQUIRED");
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    void currentReceiptNeverCreatesLink() {
        requestClosure("ENDED");
        var another = security.createLoginContext(login.accountId(), null);
        var storedId = storeSession(another);
        var before = snapshot();
        var failure = assertThrows(ConversationException.class,
                () -> service.currentReceipt(another, childId, conversationId, storedId));
        assertThat(failure.code()).isEqualTo("CHILD_SESSION_REQUIRED");
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    void currentReceiptRejectsDeletedSessionWithoutUndoingEnd() {
        service.end(login, childId, conversationId, sessionId);
        var before = snapshot();
        sessions.deleteById(sessionId);
        assertThrows(InsufficientAuthenticationException.class,
                () -> service.currentReceipt(login, childId, conversationId, sessionId));
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    @Timeout(25)
    void acceptedTurnDrainsBeforeEnd() throws Exception {
        // 발화 INSERT 후 커밋을 보류하고 종료 요청이 같은 잠금을 기다리는지 확인한다.
        doReturn(START.plusSeconds(1)).when(repository).currentTime();
        var inserted = new CompletableFuture<Integer>();
        var release = new CountDownLatch(1);
        ConversationTurnRepository target = AopTestUtils.getUltimateTargetObject(turns);
        doAnswer(call -> {
            var result = call.callRealMethod();
            inserted.complete(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
            assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
            return result;
        }).when(target).insertProcessing(any(), any(), any(), anyString(), anyInt(), any(), any());

        try (var workers = Executors.newFixedThreadPool(2)) {
            var turn = workers.submit(() -> acceptance.accept(login, childId, conversationId,
                    UUID.randomUUID(), new byte[] {1}));
            int blocker = inserted.get(5, TimeUnit.SECONDS);
            doReturn(REQUESTED).when(repository).currentTime();
            var end = workers.submit(() -> service.end(login, childId, conversationId, sessionId));
            try {
                awaitBlockedEnd(blocker);
            } finally {
                release.countDown();
            }
            var accepted = turn.get(10, TimeUnit.SECONDS);
            assertThat(end.get(10, TimeUnit.SECONDS)).isEqualTo(
                    new EndPendingReceipt(conversationId, ConversationStatus.CLOSING));
            var deadline = accepted.processingDeadlineAt();
            assertThat(deadline).isAtSameInstantAs(START.plusSeconds(61));
            assertThat(jdbc.queryForList("SELECT processing_deadline_at FROM conversation_turns WHERE conversation_id = ?",
                    OffsetDateTime.class, conversationId)).singleElement().satisfies(at ->
                            assertThat(at).isAtSameInstantAs(deadline));
            doReturn(deadline.minusNanos(1_000)).when(repository).currentTime();
            var text = new AllowedTextPolicy().select(TextVisibility.VISIBLE, true, true, "known-test-text");
            assertThat(results.succeed(accepted.completionPermit().orElseThrow(), text, null).changed()).isTrue();
            var receipt = (EndReceipt) service.end(login, childId, conversationId, sessionId);
            assertThat(receipt.summaryStatus()).isEqualTo(SummaryStatus.PENDING);
            assertThat(receipt.endedAt()).isAtSameInstantAs(deadline.minusNanos(1_000));
            assertThat(jdbc.queryForList("SELECT status FROM conversation_turns WHERE conversation_id = ?",
                    String.class, conversationId)).containsExactly("SUCCEEDED");
        } finally {
            release.countDown();
        }
    }

    @Test
    @Timeout(25)
    void endWinsBeforeAcceptance() throws Exception {
        try (var worker = Executors.newSingleThreadExecutor()) {
            var pending = transaction.execute(_ -> {
                var ended = service.end(login, childId, conversationId, sessionId);
                assertThat(ended).isInstanceOf(EndReceipt.class);
                var turn = worker.submit(() -> acceptance.accept(login, childId, conversationId,
                        UUID.randomUUID(), new byte[] {1}));
                awaitBlockedEnd();
                return turn;
            });
            var failure = assertThrows(ExecutionException.class, () -> pending.get(10, TimeUnit.SECONDS));
            assertThat(failure.getCause()).isInstanceOfSatisfying(ConversationException.class,
                    rejection -> assertThat(rejection.code()).isEqualTo("CONVERSATION_ENDED"));
        }
        assertThat(jdbc.queryForList("SELECT id FROM conversation_turns WHERE conversation_id = ?", conversationId))
                .isEmpty();
    }

    @Test
    @Timeout(25)
    void twoEligibleBrowsersKeepFirstBoundary() throws Exception {
        var second = security.createLoginContext(login.accountId(), null);
        var secondId = storeSession(second);
        doReturn(REQUESTED.minusNanos(1_000)).when(repository).currentTime();
        resumeService.resume(second, childId, conversationId, secondId);
        doReturn(REQUESTED).when(repository).currentTime();

        try (var worker = Executors.newSingleThreadExecutor()) {
            var pending = transaction.execute(_ -> {
                assertThat(service.end(login, childId, conversationId, sessionId)).isInstanceOf(EndReceipt.class);
                var retry = worker.submit(() -> service.end(second, childId, conversationId, secondId));
                awaitBlockedEnd();
                doReturn(REQUESTED.plusSeconds(5)).when(repository).currentTime();
                return retry;
            });
            var receipt = (EndReceipt) pending.get(10, TimeUnit.SECONDS);
            assertEnded(receipt, REQUESTED, REQUESTED);
            assertThat(recoveryUntil(second)).isAtSameInstantAs(RECOVERY_END);
            assertThat(jdbc.queryForList("SELECT session_security_id FROM conversation_session_links WHERE conversation_id = ?",
                    UUID.class, conversationId)).containsExactlyInAnyOrder(login.securityContextId(), second.securityContextId());
            var ended = snapshot();
            doReturn(RECOVERY_END.minusNanos(1_000)).when(repository).currentTime();
            assertThat(service.end(login, childId, conversationId, sessionId)).isEqualTo(receipt);
            assertThat(service.end(second, childId, conversationId, secondId)).isEqualTo(receipt);
            assertThat(snapshot()).isEqualTo(ended);
        }
    }

    private void lockEndRow(String lock) {
        // 존재하지 않는 대상도 상위 행에서 기다리는 동안 로그인 상태가 달라질 수 있다.
        if (lock.equals("MISSING_CHILD")) {
            assertThat(jdbc.queryForObject("SELECT id FROM accounts WHERE id = ? FOR UPDATE",
                    UUID.class, login.accountId())).isEqualTo(login.accountId());
            return;
        }
        if (lock.equals("MISSING_CONVERSATION")) {
            assertThat(jdbc.queryForObject("SELECT id FROM children WHERE id = ? FOR UPDATE",
                    UUID.class, childId)).isEqualTo(childId);
            return;
        }
        var sql = switch (lock) {
            case "CONVERSATION" -> "SELECT id FROM conversations WHERE id = ? FOR UPDATE";
            case "TURN" -> """
                    SELECT id FROM conversation_turns WHERE conversation_id = ? AND status = 'PROCESSING' FOR UPDATE
                    """;
            case "CLOSURE_LINK", "ENDED_LINK" -> """
                    SELECT session_security_id FROM conversation_session_links WHERE conversation_id = ? FOR UPDATE
                    """;
            default -> throw new IllegalArgumentException(lock);
        };
        assertThat(jdbc.queryForList(sql, UUID.class, conversationId)).hasSize(1);
    }

    private void awaitBlockedEnd() {
        awaitBlockedEnd(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
    }

    private void awaitBlockedEnd(int blocker) {
        var limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < limit) {
            if (Boolean.TRUE.equals(jdbc.queryForObject("""
                    SELECT EXISTS (SELECT 1 FROM pg_locks
                        WHERE NOT granted AND ? = ANY(pg_blocking_pids(pid)))
                    """, Boolean.class, blocker))) {
                return;
            }
        }
        throw new AssertionError("종료 요청이 테스트 트랜잭션의 잠금을 기다리지 않았습니다.");
    }

    private void assertSessionRequired(AuthenticatedSession caller, String storedId) {
        var before = snapshot();
        var failure = assertThrows(ConversationException.class,
                () -> service.end(caller, childId, conversationId, storedId));

        assertThat(failure.code()).isEqualTo("CHILD_SESSION_REQUIRED");
        assertThat(snapshot()).isEqualTo(before);
    }

    // 서비스 트랜잭션 밖에서 대상 대화의 모든 행을 다시 읽어 삽입·변경·삭제를 확인한다.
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

    private void requestClosure(String expectedStatus) {
        var result = coordinator.reconcile(login.accountId(), childId, conversationId,
                ConversationClosureCoordinator.Trigger.REQUEST_END);
        assertThat(result.state().status()).isEqualTo(expectedStatus);
    }

    private UUID insertProcessingTurn() {
        var turnId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO conversation_turns (id, conversation_id, client_request_id, request_hash, sequence,
                    status, child_text_visibility, reply_text_visibility, created_at, processing_deadline_at)
                VALUES (?, ?, ?, ?, 1, 'PROCESSING', 'OMITTED', 'OMITTED', ?, ?)
                """, turnId, conversationId, UUID.randomUUID(), "a".repeat(64), START.plusSeconds(1), DEADLINE);
        return turnId;
    }

    private void assertPending(UUID turnId) {
        assertThat(service.end(login, childId, conversationId, sessionId))
                .isEqualTo(new EndPendingReceipt(conversationId, ConversationStatus.CLOSING));
        assertThat(jdbc.queryForMap("SELECT status, ended_at FROM conversations WHERE id = ?", conversationId))
                .containsEntry("status", "CLOSING").containsEntry("ended_at", null);
        assertThat(jdbc.queryForObject("SELECT end_requested_at FROM conversations WHERE id = ?",
                OffsetDateTime.class, conversationId)).isAtSameInstantAs(REQUESTED);
        assertThat(jdbc.queryForObject("SELECT status FROM conversation_turns WHERE id = ?", String.class, turnId))
                .isEqualTo("PROCESSING");
        assertThat(jdbc.queryForObject("SELECT processing_deadline_at FROM conversation_turns WHERE id = ?",
                OffsetDateTime.class, turnId)).isAtSameInstantAs(DEADLINE);
        assertThat(recoveryUntil(login)).isNull();
    }

    private void assertEnded(EndReceipt receipt, OffsetDateTime requestedAt, OffsetDateTime endedAt) {
        assertThat(receipt.conversationId()).isEqualTo(conversationId);
        assertThat(receipt.status()).isEqualTo(ConversationStatus.ENDED);
        assertThat(receipt.endedAt()).isAtSameInstantAs(endedAt);
        assertThat(receipt.summaryStatus()).isEqualTo(SummaryStatus.EMPTY);
        assertThat(jdbc.queryForMap("""
                SELECT status, end_reason, summary_status FROM conversations WHERE id = ?
                """, conversationId))
                .containsEntry("status", "ENDED")
                .containsEntry("end_reason", "MANUAL")
                .containsEntry("summary_status", "EMPTY");
        assertThat(jdbc.queryForObject("SELECT end_requested_at FROM conversations WHERE id = ?",
                OffsetDateTime.class, conversationId)).isAtSameInstantAs(requestedAt);
        assertThat(jdbc.queryForObject("SELECT ended_at FROM conversations WHERE id = ?",
                OffsetDateTime.class, conversationId)).isAtSameInstantAs(endedAt);
        // 처리 대기가 길어져도 복구 기한은 실제 종료 시각을 기준으로 한다.
        assertThat(recoveryUntil(login)).isAtSameInstantAs(endedAt.plusSeconds(600));
    }

    private OffsetDateTime recoveryUntil(AuthenticatedSession caller) {
        return jdbc.queryForObject("""
                SELECT end_recovery_until FROM conversation_session_links
                WHERE session_security_id = ? AND conversation_id = ?
                """, OffsetDateTime.class, caller.securityContextId(), conversationId);
    }

    private AuthenticatedSession createOwner(UUID ownerChildId) {
        var accountId = UUID.randomUUID();
        jdbc.update("INSERT INTO accounts (id, email) VALUES (?, ?)", accountId, accountId + "@example.invalid");
        jdbc.update("""
                INSERT INTO children (id, account_id, name, nickname, birth_date, gender, character_id)
                VALUES (?, ?, '가나', '별이', DATE '2020-05-12', 'FEMALE', 'dodam-girl')
                """, ownerChildId, accountId);
        return security.createLoginContext(accountId, null);
    }

    private String storeSession(AuthenticatedSession context) {
        Session session = sessions.createSession();
        var principal = SecurityContextHolder.createEmptyContext();
        principal.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                context.accountId().toString(), null, List.of(new SimpleGrantedAuthority("ROLE_USER"))));
        session.setAttribute(AuthenticatedSessionService.ACCOUNT_ID, context.accountId());
        session.setAttribute(AuthenticatedSessionService.SECURITY_CONTEXT_ID, context.securityContextId());
        session.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY, principal);
        return session.getId();
    }
}
