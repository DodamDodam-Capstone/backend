package com.dodamdodam.backend.auth.session;

import com.dodamdodam.backend.TestcontainersConfiguration;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.InsufficientAuthenticationException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.session.Session;
import org.springframework.session.SessionRepository;
import org.springframework.session.jdbc.JdbcIndexedSessionRepository;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.ArgumentMatchers.anyString;

/** 요청 객체와 분리된 실제 JDBC 저장 상태로 공통 재검증 계약을 확인한다. */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"spring.session.jdbc.cleanup-cron=-", "spring.datasource.hikari.maximum-pool-size=2",
                "spring.datasource.hikari.connection-timeout=1000"})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class StoredSessionValidationTests {

    @Autowired private AuthenticatedSessionService authentication;
    @Autowired private JdbcIndexedSessionRepository sessions;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private SessionSecurityRepository security;
    @MockitoSpyBean private TransactionalStoredSessionLookup transactionalLookup;

    @BeforeEach
    void clearDatabase() {
        jdbc.update("DELETE FROM SPRING_SESSION");
        jdbc.update("DELETE FROM session_security");
        jdbc.update("DELETE FROM accounts");
    }

    @ParameterizedTest
    @ValueSource(longs = {-1, 1800})
    void returnsTheReloadedValidSessionWithoutChangingItsLifetime(long inactiveSeconds) {
        var fixture = authenticated(inactiveSeconds);

        var stored = authentication.requireCurrentStoredSession(fixture.session().getId(), fixture.context());

        assertThat(stored).isNotSameAs(fixture.session());
        assertThat(stored.getId()).isEqualTo(fixture.session().getId());
        assertThat(stored.getMaxInactiveInterval()).isEqualTo(Duration.ofSeconds(inactiveSeconds));
        assertThat(stored.<UUID>getAttribute(AuthenticatedSessionService.ACCOUNT_ID))
                .isEqualTo(fixture.context().accountId());
        assertThat(stored.<UUID>getAttribute(AuthenticatedSessionService.SECURITY_CONTEXT_ID))
                .isEqualTo(fixture.context().securityContextId());
    }

    @Test
    void rejectsDeletedSessionEvenWhileTheOriginalObjectAndBusinessContextRemainValid() {
        var fixture = authenticated(-1);
        sessions.deleteById(fixture.session().getId());

        assertInvalid(fixture);
    }

    @Test
    void rejectsExpiredStoredSession() {
        var fixture = authenticated(60);
        updateStoredSession(sessions, fixture.session().getId(), session ->
                session.setLastAccessedTime(Instant.now().minusSeconds(120)));

        assertInvalid(fixture);
    }

    @ParameterizedTest
    @ValueSource(strings = {"ACCOUNT", "CONTEXT", "PRINCIPAL", "MISSING_SECURITY"})
    void rejectsStoredLoginContextThatDiffersFromTheExpectedContext(String changed) {
        var fixture = authenticated(-1);
        // 별도 조회 객체에 저장하여 최초 객체가 아닌 JDBC 상태를 검사하는지 확인한다.
        updateStoredSession(sessions, fixture.session().getId(), changedSession -> {
            switch (changed) {
                case "ACCOUNT" -> {
                    var other = authenticated(-1);
                    changedSession.setAttribute(AuthenticatedSessionService.ACCOUNT_ID, other.context().accountId());
                    changedSession.setAttribute(AuthenticatedSessionService.SECURITY_CONTEXT_ID, other.context().securityContextId());
                    changedSession.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY,
                            other.session().getAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY));
                }
                case "CONTEXT" -> {
                    var otherContext = UUID.randomUUID();
                    jdbc.update("INSERT INTO session_security (id, account_id, session_version) VALUES (?, ?, 0)",
                            otherContext, fixture.context().accountId());
                    changedSession.setAttribute(AuthenticatedSessionService.SECURITY_CONTEXT_ID, otherContext);
                }
                case "PRINCIPAL" -> changedSession.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY,
                        securityContext(UUID.randomUUID()));
                case "MISSING_SECURITY" -> changedSession.removeAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY);
                default -> throw new AssertionError("Unknown fixture");
            }
        });

        assertInvalid(fixture);
    }

    @ParameterizedTest
    @ValueSource(strings = {"MISSING", "REVOKED", "EXPIRED", "VERSION"})
    void rejectsInvalidBusinessSession(String invalid) {
        var fixture = authenticated(-1);
        switch (invalid) {
            case "MISSING" -> jdbc.update("DELETE FROM session_security WHERE id = ?", fixture.context().securityContextId());
            case "REVOKED" -> jdbc.update("UPDATE session_security SET revoked_at = clock_timestamp() WHERE id = ?",
                    fixture.context().securityContextId());
            case "EXPIRED" -> jdbc.update("UPDATE session_security SET expires_at = clock_timestamp() WHERE id = ?",
                    fixture.context().securityContextId());
            case "VERSION" -> jdbc.update("UPDATE accounts SET session_version = 1 WHERE id = ?", fixture.context().accountId());
            default -> throw new AssertionError("Unknown fixture");
        }

        assertInvalid(fixture);
    }

    @ParameterizedTest
    @ValueSource(strings = {"SPRING_SESSION", "SPRING_SESSION_ATTRIBUTES", "session_security"})
    void distinguishesJdbcLookupFailureFromInvalidAuthentication(String table) {
        var fixture = authenticated(-1);
        // 테스트 전용 DB에서만 장애를 주입하고 실패해도 원래 테이블을 복원한다.
        jdbc.execute("ALTER TABLE " + table + " RENAME TO unavailable_stored_session");
        try {
            assertThatThrownBy(() -> authentication.requireCurrentStoredSession(fixture.session().getId(), fixture.context()))
                    .isInstanceOf(AuthStateUnavailableException.class)
                    .hasCauseInstanceOf(org.springframework.dao.DataAccessException.class);
            assertThatThrownBy(() -> new TransactionTemplate(transactions).executeWithoutResult(_ ->
                    authentication.requireCurrentStoredSessionCheckedAt(fixture.session().getId(), fixture.context())))
                    .isInstanceOf(AuthStateUnavailableException.class)
                    .hasCauseInstanceOf(org.springframework.dao.DataAccessException.class);
        }
        finally {
            jdbc.execute("ALTER TABLE unavailable_stored_session RENAME TO " + table);
        }
    }

    private void assertInvalid(Fixture fixture) {
        assertThatThrownBy(() -> authentication.requireCurrentStoredSession(fixture.session().getId(), fixture.context()))
                .isInstanceOf(InsufficientAuthenticationException.class);
        assertThatThrownBy(() -> new TransactionTemplate(transactions).executeWithoutResult(_ ->
                authentication.requireCurrentStoredSessionCheckedAt(fixture.session().getId(), fixture.context())))
                .isInstanceOf(InsufficientAuthenticationException.class);
    }

    /** MANDATORY는 외부 진입에도 적용되며 self-invocation의 실제 Tx는 기존 진입 메서드가 보장한다. */
    @Test
    void requiresAnExistingTransactionForBothContextChecksAndTheTimedStoredLookup() {
        var fixture = authenticated(-1);
        assertThatThrownBy(() -> security.requireCurrentContextForUpdate(
                fixture.context().accountId(), fixture.context().securityContextId()))
                .isInstanceOf(org.springframework.transaction.IllegalTransactionStateException.class);
        assertThatThrownBy(() -> security.requireCurrentContextAfterLock(
                fixture.context().accountId(), fixture.context().securityContextId()))
                .isInstanceOf(org.springframework.transaction.IllegalTransactionStateException.class);
        assertThatThrownBy(() -> authentication.requireCurrentStoredSessionCheckedAt(fixture.session().getId(), fixture.context()))
                .isInstanceOf(org.springframework.transaction.IllegalTransactionStateException.class);
    }

    /** 반환 시각을 조작하지 않고 JDBC 세션 읽기 직후보다 늦은 clock_timestamp와 동일 연결을 확인한다. */
    @Test
    void returnsTheActualContextTimeAfterStoredSessionLookupInsteadOfTheTransactionStart() {
        var fixture = authenticated(-1);
        var afterStoredRead = new java.util.concurrent.atomic.AtomicReference<OffsetDateTime>();
        TransactionalStoredSessionLookup target = AopTestUtils.getUltimateTargetObject(transactionalLookup);
        doAnswer(invocation -> {
            var stored = invocation.callRealMethod();
            afterStoredRead.set(dbTime());
            return stored;
        }).when(target).findById(anyString());

        new TransactionTemplate(transactions).executeWithoutResult(_ -> {
            var start = jdbc.queryForObject("SELECT CURRENT_TIMESTAMP", OffsetDateTime.class);
            var pid = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
            security.requireCurrentContextForUpdate(fixture.context().accountId(), fixture.context().securityContextId());
            security.requireCurrentContextAfterLock(fixture.context().accountId(), fixture.context().securityContextId());
            var checkedAt = authentication.requireCurrentStoredSessionCheckedAt(fixture.session().getId(), fixture.context());

            assertThat(checkedAt).isAfter(start).isAfterOrEqualTo(afterStoredRead.get()).isBeforeOrEqualTo(dbTime());
            assertThat(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class)).isEqualTo(pid);
        });
    }

    /** 실제 계정 잠금 대기를 확인한 뒤 해제하며 Tx 시작 이후의 실제 DB 시각을 검증한다. */
    @Test
    void returnsFreshDatabaseTimeAfterWaitingForTheInitialAccountLock() throws Exception {
        var fixture = authenticated(-1);
        var waitingPid = new CompletableFuture<Integer>();
        var worker = new java.util.concurrent.atomic.AtomicReference<CompletableFuture<OffsetDateTime>>();
        var releasedAt = new TransactionTemplate(transactions).execute(_ -> {
            jdbc.queryForList("SELECT id FROM accounts WHERE id = ? FOR UPDATE", fixture.context().accountId());
            worker.set(CompletableFuture.supplyAsync(() -> new TransactionTemplate(transactions).execute(status -> {
                waitingPid.complete(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                security.requireCurrentContextForUpdate(fixture.context().accountId(), fixture.context().securityContextId());
                security.requireCurrentContextAfterLock(fixture.context().accountId(), fixture.context().securityContextId());
                return authentication.requireCurrentStoredSessionCheckedAt(fixture.session().getId(), fixture.context());
            })));
            try {
                var pid = waitingPid.get(5, TimeUnit.SECONDS);
                long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (!Boolean.TRUE.equals(jdbc.queryForObject(
                        "SELECT cardinality(pg_blocking_pids(?)) > 0", Boolean.class, pid))) {
                    if (System.nanoTime() > until) {
                        throw new AssertionError("실제 계정 잠금 대기를 확인하지 못했습니다.");
                    }
                    Thread.yield();
                }
                return dbTime();
            } catch (Exception failure) {
                throw new AssertionError(failure);
            }
        });
        assertThat(worker.get().get(5, TimeUnit.SECONDS)).isAfterOrEqualTo(releasedAt);
    }

    /** 같은 잠금을 계속 보유해도 시간 경과에 따른 실제 문맥 만료를 거부하고 업무 변경을 롤백한다. */
    @Test
    void rejectsTheRealDatabaseExpiryBoundaryWithoutReplacingTheReturnedTime() {
        var fixture = authenticated(-1);
        var before = jdbc.queryForMap("SELECT * FROM accounts WHERE id = ?", fixture.context().accountId());
        assertThatThrownBy(() -> new TransactionTemplate(transactions).executeWithoutResult(_ -> {
            security.requireCurrentContextForUpdate(fixture.context().accountId(), fixture.context().securityContextId());
            jdbc.update("""
                    UPDATE session_security SET expires_at = clock_timestamp() + INTERVAL '2 seconds' WHERE id = ?
                    """, fixture.context().securityContextId());
            var expiresAt = jdbc.queryForObject("SELECT expires_at FROM session_security WHERE id = ?",
                    OffsetDateTime.class, fixture.context().securityContextId());
            assertThat(authentication.requireCurrentStoredSessionCheckedAt(fixture.session().getId(), fixture.context()))
                    .isBefore(expiresAt);
            jdbc.update("UPDATE accounts SET email = 'expiry-rollback@example.invalid' WHERE id = ?", fixture.context().accountId());
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (dbTime().isBefore(expiresAt)) {
                if (System.nanoTime() > until) {
                    throw new AssertionError("DB 시각이 문맥 만료 경계에 도달하지 않았습니다.");
                }
                Thread.yield();
            }
            assertThatThrownBy(() -> security.requireCurrentContextAfterLock(
                    fixture.context().accountId(), fixture.context().securityContextId()))
                    .isInstanceOf(InsufficientAuthenticationException.class);
            authentication.requireCurrentStoredSessionCheckedAt(fixture.session().getId(), fixture.context());
        })).isInstanceOf(InsufficientAuthenticationException.class);
        assertThat(jdbc.queryForMap("SELECT * FROM accounts WHERE id = ?", fixture.context().accountId())).isEqualTo(before);
    }

    /** equality는 PostgreSQL의 실제 마이크로초 값을 사용해 기존 strict-before 정책을 확인한다. */
    @Test
    void contextValidityRejectsEqualityAtTheDatabasePrecision() {
        var now = dbTime();
        assertThat(new SessionSecurityRepository.SessionValidity(0, 0, null, now, now).isValid()).isFalse();
        assertThat(new SessionSecurityRepository.SessionValidity(0, 0, null, now.plusNanos(1_000), now).isValid()).isTrue();
    }

    private OffsetDateTime dbTime() {
        return jdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class);
    }

    /** 작은 풀을 전부 점유해도 업무 Tx 안의 검증이 추가 커넥션을 요구하지 않는다. */
    @Test
    void concurrentTransactionalValidationDoesNotBorrowAnAdditionalConnection() throws Exception {
        var fixture = authenticated(-1);
        var ready = new CountDownLatch(2);
        var resume = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            java.util.concurrent.Callable<Void> validate = () -> {
                new TransactionTemplate(transactions).executeWithoutResult(_ -> {
                    var connection = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
                    ready.countDown();
                    try {
                        if (!resume.await(5, TimeUnit.SECONDS)) {
                            throw new AssertionError("풀 점유 대기가 끝나지 않았습니다.");
                        }
                    } catch (InterruptedException failure) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(failure);
                    }
                    authentication.requireCurrentStoredSession(fixture.session().getId(), fixture.context());
                    authentication.requireCurrentStoredSessionCheckedAt(fixture.session().getId(), fixture.context());
                    assertThat(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class)).isEqualTo(connection);
                });
                return null;
            };
            var first = executor.submit(validate);
            var second = executor.submit(validate);
            try {
                assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            } finally {
                resume.countDown();
            }
            first.get(5, TimeUnit.SECONDS);
            second.get(5, TimeUnit.SECONDS);
        }
    }

    /** Spring 메타데이터와 달라도 실제 격리 수준으로 삭제 후 재검증과 업무 롤백을 결정한다. */
    @ParameterizedTest
    @CsvSource({"READ COMMITTED,INVALID", "REPEATABLE READ,UNAVAILABLE", "SERIALIZABLE,UNAVAILABLE"})
    void rejectsDeletedSessionAccordingToTheActualConnectionIsolation(String isolation, String rejection) {
        var fixture = authenticated(-1);
        var before = jdbc.queryForMap("SELECT * FROM accounts WHERE id = ?", fixture.context().accountId());
        Class<? extends RuntimeException> expected = rejection.equals("INVALID")
                ? InsufficientAuthenticationException.class : AuthStateUnavailableException.class;

        assertThatThrownBy(() -> new TransactionTemplate(transactions).executeWithoutResult(_ -> {
            // SQL로 설정하여 Spring의 DEFAULT 메타데이터만 검사하면 놓치는 조건을 재현한다.
            jdbc.execute("SET TRANSACTION ISOLATION LEVEL " + isolation);
            assertThat(TransactionSynchronizationManager.getCurrentTransactionIsolationLevel()).isNull();
            jdbc.queryForList("SELECT id FROM accounts WHERE id = ? FOR UPDATE", fixture.context().accountId());
            jdbc.queryForList("SELECT id FROM session_security WHERE id = ? FOR UPDATE", fixture.context().securityContextId());
            jdbc.update("UPDATE accounts SET email = 'rollback-check@example.invalid' WHERE id = ?", fixture.context().accountId());
            try {
                CompletableFuture.runAsync(() -> sessions.deleteById(fixture.session().getId())).get(5, TimeUnit.SECONDS);
            } catch (Exception failure) {
                throw new AssertionError("독립된 세션 삭제 커밋을 확인하지 못했습니다.", failure);
            }
            authentication.requireCurrentStoredSession(fixture.session().getId(), fixture.context());
        })).isInstanceOf(expected);

        assertThat(jdbc.queryForMap("SELECT * FROM accounts WHERE id = ?", fixture.context().accountId())).isEqualTo(before);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM SPRING_SESSION WHERE SESSION_ID = ?",
                Integer.class, fixture.session().getId())).isZero();
    }

    /** 업무 롤백과 원래 저장소의 독립적인 만료 세션 삭제를 구분한다. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void transactionalExpirationValidationLeavesPhysicalCleanupToSpringSession(boolean cleanupBeforeRollback) {
        var fixture = authenticated(60);
        updateStoredSession(sessions, fixture.session().getId(), session ->
                session.setLastAccessedTime(Instant.now().minusSeconds(120)));

        assertThatThrownBy(() -> new TransactionTemplate(transactions).executeWithoutResult(_ -> {
            assertThatThrownBy(() -> authentication.requireCurrentStoredSession(fixture.session().getId(), fixture.context()))
                    .isInstanceOf(InsufficientAuthenticationException.class);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM SPRING_SESSION WHERE SESSION_ID = ?",
                    Integer.class, fixture.session().getId())).isEqualTo(1);
            if (cleanupBeforeRollback) {
                assertThat((Session) sessions.findById(fixture.session().getId())).isNull();
            }
            throw new InsufficientAuthenticationException("로그인이 필요합니다.");
        })).isInstanceOf(InsufficientAuthenticationException.class);

        assertThat(jdbc.queryForObject("SELECT count(*) FROM SPRING_SESSION WHERE SESSION_ID = ?",
                Integer.class, fixture.session().getId())).isEqualTo(cleanupBeforeRollback ? 0 : 1);
        sessions.cleanUpExpiredSessions();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM SPRING_SESSION WHERE SESSION_ID = ?",
                Integer.class, fixture.session().getId())).isZero();
    }

    /** 유효한 업무 문맥과 JDBC 세션을 만들고 원본 객체를 유지한다. */
    private Fixture authenticated(long inactiveSeconds) {
        var context = new AuthenticatedSession(UUID.randomUUID(), UUID.randomUUID());
        jdbc.update("INSERT INTO accounts (id, email) VALUES (?, ?)", context.accountId(), context.accountId() + "@example.invalid");
        jdbc.update("INSERT INTO session_security (id, account_id, session_version) VALUES (?, ?, 0)",
                context.securityContextId(), context.accountId());
        Session session = sessions.createSession();
        session.setMaxInactiveInterval(Duration.ofSeconds(inactiveSeconds));
        session.setAttribute(AuthenticatedSessionService.ACCOUNT_ID, context.accountId());
        session.setAttribute(AuthenticatedSessionService.SECURITY_CONTEXT_ID, context.securityContextId());
        session.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY, securityContext(context.accountId()));
        return new Fixture(session, context);
    }

    /** 비공개 JDBC 구현 타입을 참조하지 않고 재조회한 세션의 변경을 저장한다. */
    private static <S extends Session> void updateStoredSession(
            SessionRepository<S> repository, String sessionId, Consumer<Session> update) {
        S session = repository.findById(sessionId);
        update.accept(session);
        repository.save(session);
    }

    private SecurityContext securityContext(UUID accountId) {
        var security = SecurityContextHolder.createEmptyContext();
        security.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(accountId.toString(), null,
                List.of(new SimpleGrantedAuthority("ROLE_USER"))));
        return security;
    }

    private record Fixture(Session session, AuthenticatedSession context) { }
}
