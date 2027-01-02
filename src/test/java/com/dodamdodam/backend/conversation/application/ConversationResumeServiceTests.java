package com.dodamdodam.backend.conversation.application;

import com.dodamdodam.backend.TestcontainersConfiguration;
import com.dodamdodam.backend.auth.session.AuthenticatedSession;
import com.dodamdodam.backend.auth.session.AuthenticatedSessionService;
import com.dodamdodam.backend.auth.session.SessionSecurityRepository;
import com.dodamdodam.backend.child.exception.ChildException;
import com.dodamdodam.backend.conversation.dto.StartConversationRequest;
import com.dodamdodam.backend.conversation.dto.TurnView;
import com.dodamdodam.backend.conversation.exception.ConversationException;
import com.dodamdodam.backend.conversation.infrastructure.ConversationRepository;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;

@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = "spring.session.jdbc.cleanup-cron=-")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ConversationResumeServiceTests {

    private static final OffsetDateTime OPEN = OffsetDateTime.parse("2026-10-03T08:00:00+09:00");
    private static final OffsetDateTime NOW = OPEN.plusMinutes(10).withNano(123456000);
    private static final OffsetDateTime MIDNIGHT = OffsetDateTime.parse("2026-10-04T00:00:00+09:00");

    @Autowired private JdbcTemplate jdbc;
    @Autowired private JdbcIndexedSessionRepository sessions;
    @Autowired private SessionSecurityRepository security;
    @Autowired private ConversationService creation;
    @Autowired private ConversationClosureCoordinator closure;
    @Autowired private ConversationResumeService service;
    @Autowired private TransactionTemplate transaction;
    @MockitoSpyBean private ConversationRepository repository;

    private Started started;
    private AuthenticatedSession login;
    private String sessionId;

    @BeforeEach
    void prepare() {
        // 시작과 이어하기를 별도 트랜잭션으로 실행하고 Spring Session은 실제 시계를 사용한다.
        doReturn(OPEN).when(repository).currentTime();
        started = startConversation();
        login = security.createLoginContext(started.owner().accountId(), null);
        sessionId = storeSession(login);
        doReturn(NOW).when(repository).currentTime();
    }

    @Test
    void bindsNewLoginButNeverGrantsEndRecovery() {
        var pending = insertProcessingTurn();
        var resumed = service.resume(login, started.childId(), started.id(), sessionId);

        assertThat(resumed.conversationId()).isEqualTo(started.id());
        assertThat(resumed.turns()).extracting(TurnView::turnId).containsExactly(pending);
        assertThat(resumed.processingTurnId()).isEqualTo(pending);
        var original = new Link(started.owner().securityContextId(), OPEN.toInstant(), null);
        var first = new Link(login.securityContextId(), NOW.toInstant(), null);
        assertThat(links(started.id())).containsExactlyInAnyOrder(original, first);

        doReturn(NOW.plusSeconds(5)).when(repository).currentTime();
        service.resume(login, started.childId(), started.id(), sessionId);
        service.verifyResumeResponse(login, started.childId(), started.id(), sessionId);
        assertThat(links(started.id())).containsExactlyInAnyOrder(original, first);
    }

    @ParameterizedTest
    @ValueSource(strings = {"2026-10-02T23:00:00Z", "2026-10-03T23:59:59+09:00"})
    void allowsOpeningAndLastSecondInKst(String time) {
        doReturn(OffsetDateTime.parse(time)).when(repository).currentTime();

        var result = service.resume(login, started.childId(), started.id(), sessionId);

        assertThat(result.turns()).isEmpty();
        assertThat(result.processingTurnId()).isNull();
        service.verifyResumeResponse(login, started.childId(), started.id(), sessionId);
    }

    @ParameterizedTest
    @CsvSource({
            "2026-10-03T07:59:59+09:00, SERVICE_HOURS_CLOSED",
            "2026-10-04T00:00:00+09:00, SERVICE_HOURS_CLOSED",
            "2026-10-04T08:00:00+09:00, CONVERSATION_CLOSING"
    })
    void rejectsOutsideWindowWithoutBinding(String time, String code) {
        doReturn(OffsetDateTime.parse(time)).when(repository).currentTime();
        assertRejectedWithoutBinding(code);
    }

    @Test
    void rejectsMismatchedChildAndForeignConversation() {
        var other = startConversation();
        var before = links(other.id());

        for (var childId : List.of(other.childId(), started.childId())) {
            assertThatThrownBy(() -> service.resume(login, childId, other.id(), sessionId))
                    .isInstanceOfAny(ChildException.class, ConversationException.class)
                    .extracting("code").isEqualTo("RESOURCE_NOT_FOUND");
        }
        assertThat(links(other.id())).isEqualTo(before);
        assertThat(links(started.id())).hasSize(1);
    }

    @ParameterizedTest
    @CsvSource({"CLOSING, CONVERSATION_CLOSING", "ENDED, CONVERSATION_ENDED"})
    void rejectsClosingAndEndedWithoutBinding(String status, String code) {
        if ("CLOSING".equals(status)) {
            insertProcessingTurn();
        }
        var closed = closure.reconcile(login.accountId(), started.childId(), started.id(),
                ConversationClosureCoordinator.Trigger.REQUEST_END);
        assertThat(closed.state().status()).isEqualTo(status);

        assertRejectedWithoutBinding(code);
        doReturn(MIDNIGHT).when(repository).currentTime();
        assertRejectedWithoutBinding("SERVICE_HOURS_CLOSED");
    }

    @Test
    void verificationNeverCreatesMissingLink() {
        var before = links(started.id());
        var failure = assertThrows(ConversationException.class,
                () -> service.verifyResumeResponse(login, started.childId(), started.id(), sessionId));

        assertThat(failure.code()).isEqualTo("CHILD_SESSION_REQUIRED");
        assertThat(links(started.id())).isEqualTo(before);
    }

    @Test
    void rejectsSessionFromAnotherLoginOfSameAccount() {
        var otherSession = storeSession(started.owner());
        assertThrows(InsufficientAuthenticationException.class,
                () -> service.resume(login, started.childId(), started.id(), otherSession));
        assertThat(links(started.id())).hasSize(1);
    }

    @Test
    void verificationRejectsDeletedStoredSession() {
        service.resume(login, started.childId(), started.id(), sessionId);
        sessions.deleteById(sessionId);

        assertThrows(InsufficientAuthenticationException.class,
                () -> service.verifyResumeResponse(login, started.childId(), started.id(), sessionId));
    }

    @Test
    void verificationRejectsMidnightAfterSuccessfulResume() {
        service.resume(login, started.childId(), started.id(), sessionId);
        var before = links(started.id());
        doReturn(MIDNIGHT).when(repository).currentTime();

        var failure = assertThrows(ConversationException.class,
                () -> service.verifyResumeResponse(login, started.childId(), started.id(), sessionId));
        assertThat(failure.code()).isEqualTo("SERVICE_HOURS_CLOSED");
        assertThat(links(started.id())).isEqualTo(before);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void verificationRechecksMidnightAfterLinkLookup(boolean linked) {
        if (linked) {
            service.resume(login, started.childId(), started.id(), sessionId);
        }
        var before = links(started.id());
        var clock = new AtomicReference<>(MIDNIGHT.minusSeconds(1));
        doAnswer(_ -> clock.get()).when(repository).currentTime();
        // 실제 연결 조회를 마친 순간 자정이 되면 연결 유무와 관계없이 시간 외로 거부한다.
        ConversationRepository target = AopTestUtils.getUltimateTargetObject(repository);
        doAnswer(invocation -> {
            var found = invocation.callRealMethod();
            clock.set(MIDNIGHT);
            return found;
        }).when(target).hasLinkForUpdate(login.securityContextId(), started.id());

        var failure = assertThrows(ConversationException.class,
                () -> service.verifyResumeResponse(login, started.childId(), started.id(), sessionId));
        assertThat(failure.code()).isEqualTo("SERVICE_HOURS_CLOSED");
        assertThat(links(started.id())).isEqualTo(before);
    }

    @Test
    void rollsBackWhenMidnightCrossesDuringBinding() {
        // 호출 횟수에 의존하지 않고 같은 트랜잭션에서 새 연결이 보인 뒤에만 자정으로 넘긴다.
        doAnswer(_ -> links(started.id()).stream().anyMatch(link -> link.contextId().equals(login.securityContextId()))
                ? MIDNIGHT : MIDNIGHT.minusSeconds(1))
                .when(repository).currentTime();

        assertRejectedWithoutBinding("SERVICE_HOURS_CLOSED");
    }

    @ParameterizedTest
    @CsvSource({"CLOSING,CONVERSATION_CLOSING", "ENDED,CONVERSATION_ENDED", "MIDNIGHT,SERVICE_HOURS_CLOSED"})
    @Timeout(25)
    void endOrMidnightWinsBeforeBind(String change, String code) throws Exception {
        if (change.equals("CLOSING")) {
            insertProcessingTurn();
        }
        var clock = new AtomicReference<>(NOW.plusSeconds(1));
        doAnswer(_ -> clock.get()).when(repository).currentTime();
        try (var worker = Executors.newSingleThreadExecutor()) {
            var pending = transaction.execute(_ -> {
                // 종료 쪽에서 먼저 잠그고, 이어하기가 실제 DB 잠금 대기에 들어간 뒤에만 커밋한다.
                var trigger = change.equals("MIDNIGHT") ? ConversationClosureCoordinator.Trigger.OBSERVE
                        : ConversationClosureCoordinator.Trigger.REQUEST_END;
                var result = closure.reconcile(login.accountId(), started.childId(), started.id(), trigger);
                assertThat(result.state().status()).isEqualTo(change.equals("MIDNIGHT") ? "ACTIVE" : change);
                var request = worker.submit(() -> assertThrows(ConversationException.class,
                        () -> service.resume(login, started.childId(), started.id(), sessionId)));
                awaitBlockedResume();
                if (change.equals("MIDNIGHT")) {
                    clock.set(MIDNIGHT);
                }
                return request;
            });
            assertThat(pending.get(10, TimeUnit.SECONDS).code()).isEqualTo(code);
        }
        assertThat(links(started.id())).extracting(Link::contextId)
                .containsExactly(started.owner().securityContextId());
    }

    @ParameterizedTest
    @CsvSource({"false,OWNER", "true,OWNER", "false,DELETED", "true,DELETED"})
    @Timeout(25)
    void deletedSessionWinsOverMissingResourceAfterLockWait(boolean verifying, String change) throws Exception {
        if (verifying) {
            service.resume(login, started.childId(), started.id(), sessionId);
        }
        var before = links(started.id());
        try (var worker = Executors.newSingleThreadExecutor()) {
            var pending = transaction.execute(_ -> {
                if ("OWNER".equals(change)) {
                    var other = UUID.randomUUID();
                    jdbc.update("INSERT INTO accounts (id, email) VALUES (?, ?)", other, other + "@example.invalid");
                    jdbc.update("UPDATE children SET account_id = ? WHERE id = ?", other, started.childId());
                } else {
                    jdbc.update("DELETE FROM conversation_session_links WHERE conversation_id = ?", started.id());
                    jdbc.update("DELETE FROM conversations WHERE id = ?", started.id());
                }
                var request = worker.submit(() -> assertThrows(InsufficientAuthenticationException.class, () -> {
                    if (verifying) {
                        service.verifyResumeResponse(login, started.childId(), started.id(), sessionId);
                    } else {
                        service.resume(login, started.childId(), started.id(), sessionId);
                    }
                }));
                awaitBlockedResume();
                sessions.deleteById(sessionId);
                return request;
            });
            pending.get(10, TimeUnit.SECONDS);
        }
        assertThat(links(started.id())).isEqualTo("OWNER".equals(change) ? before : List.of());
    }

    private void awaitBlockedResume() {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (Boolean.TRUE.equals(jdbc.queryForObject("""
                    SELECT EXISTS (SELECT 1 FROM pg_locks
                        WHERE NOT granted AND pg_backend_pid() = ANY(pg_blocking_pids(pid)))
                    """, Boolean.class))) {
                return;
            }
        }
        throw new AssertionError("이어하기가 다른 트랜잭션의 잠금을 기다리지 않았습니다.");
    }

    private void assertRejectedWithoutBinding(String code) {
        var before = links(started.id());
        var failure = assertThrows(ConversationException.class,
                () -> service.resume(login, started.childId(), started.id(), sessionId));
        assertThat(failure.code()).isEqualTo(code);
        assertThat(links(started.id())).isEqualTo(before);
    }

    private Started startConversation() {
        var accountId = UUID.randomUUID();
        var childId = UUID.randomUUID();
        jdbc.update("INSERT INTO accounts (id, email) VALUES (?, ?)", accountId, accountId + "@example.invalid");
        var owner = security.createLoginContext(accountId, null);
        jdbc.update("""
                INSERT INTO children (id, account_id, name, nickname, birth_date, gender, character_id)
                VALUES (?, ?, '가나', '별이', DATE '2020-05-12', 'FEMALE', 'dodam-girl')
                """, childId, accountId);
        var result = creation.create(owner, childId, new StartConversationRequest(UUID.randomUUID())).result();
        return new Started(owner, childId, result.conversationId());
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

    private UUID insertProcessingTurn() {
        var id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO conversation_turns (id, conversation_id, client_request_id, request_hash, sequence,
                    status, child_text_visibility, reply_text_visibility, created_at, processing_deadline_at)
                VALUES (?, ?, ?, ?, 1, 'PROCESSING', 'OMITTED', 'OMITTED', ?, ?)
                """, id, started.id(), UUID.randomUUID(), "a".repeat(64), NOW, NOW.plusSeconds(30));
        return id;
    }

    private List<Link> links(UUID conversationId) {
        return jdbc.query("""
                SELECT session_security_id, bound_at, end_recovery_until
                FROM conversation_session_links WHERE conversation_id = ? ORDER BY session_security_id
                """, (row, _) -> {
            var until = row.getObject("end_recovery_until", OffsetDateTime.class);
            return new Link(row.getObject("session_security_id", UUID.class),
                    row.getObject("bound_at", OffsetDateTime.class).toInstant(), until == null ? null : until.toInstant());
        }, conversationId);
    }

    private record Started(AuthenticatedSession owner, UUID childId, UUID id) { }
    private record Link(UUID contextId, Instant boundAt, Instant recoveryUntil) { }
}
