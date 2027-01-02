package com.dodamdodam.backend.home.application;

import com.dodamdodam.backend.auth.session.AuthenticatedSession;
import com.dodamdodam.backend.auth.session.AuthenticatedSessionService;
import com.dodamdodam.backend.auth.session.AuthStateUnavailableException;
import com.dodamdodam.backend.auth.session.SessionSecurityRepository;
import com.dodamdodam.backend.child.application.ChildService;
import com.dodamdodam.backend.child.dto.ChildContext;
import com.dodamdodam.backend.child.exception.ChildException;
import com.dodamdodam.backend.conversation.application.ConversationClosureCoordinator;
import com.dodamdodam.backend.conversation.application.ConversationClosureCoordinator.Trigger;
import com.dodamdodam.backend.conversation.application.ConversationClosureCoordinator.ClosureResult;
import com.dodamdodam.backend.conversation.exception.ConversationException;
import com.dodamdodam.backend.conversation.infrastructure.ConversationClosureRepository;
import com.dodamdodam.backend.conversation.infrastructure.ConversationRepository;
import com.dodamdodam.backend.conversation.infrastructure.ConversationRepository.StoredConversation;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.security.authentication.InsufficientAuthenticationException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/** DB·HTTP 없이 기존 협력 객체의 상태와 잠금 대기 후 시각을 조합한다. */
class ChildHomeServiceTests {

    private static final AuthenticatedSession SESSION = new AuthenticatedSession(UUID.randomUUID(), UUID.randomUUID());
    private static final UUID CHILD = UUID.randomUUID();
    private static final UUID CONVERSATION = UUID.randomUUID();
    private static final OffsetDateTime NOW = OffsetDateTime.parse("2026-10-03T13:00:00+09:00");
    private static final OffsetDateTime MIDNIGHT = OffsetDateTime.parse("2026-10-04T00:00:00+09:00");
    private static final ChildContext CONTEXT = new ChildContext(CHILD, "가나", "별이", LocalDate.of(2020, 5, 12),
            List.of("공룡"), "test-character", OffsetDateTime.parse("2026-10-01T06:00:00+09:00"));
    private final SessionSecurityRepository security = mock(SessionSecurityRepository.class);
    private final ChildService children = mock(ChildService.class);
    private final ConversationRepository conversations = mock(ConversationRepository.class);
    private final ConversationClosureRepository expiration = mock(ConversationClosureRepository.class);
    private final ConversationClosureCoordinator closure = mock(ConversationClosureCoordinator.class);
    private static final String SESSION_ID = UUID.randomUUID().toString();
    private final AuthenticatedSessionService authentication = mock(AuthenticatedSessionService.class);
    private final ChildHomeService service = new ChildHomeService(security, children, conversations, expiration, closure, authentication);

    @BeforeEach
    void prepare() {
        when(children.getChildContext(CHILD)).thenReturn(CONTEXT);
        when(authentication.requireCurrentStoredSessionCheckedAt(SESSION_ID, SESSION)).thenReturn(NOW);
        when(conversations.currentTime()).thenReturn(NOW);
        when(conversations.findUnendedForUpdate(CHILD)).thenReturn(Optional.empty());
        when(closure.reconcile(eq(SESSION.accountId()), eq(CHILD), eq(CONVERSATION), eq(Trigger.OBSERVE), any(Runnable.class)))
                .thenAnswer(_ -> new ClosureResult(null, false, conversations.currentTime()));
    }

    @AfterEach
    void neverCreatesRowsOrDirectlyChangesClosureAndRecovery() {
        verify(children, never()).create(any(), any());
        verify(conversations, never()).insertActive(any(), any(), any(), any(), any());
        verify(conversations, never()).insertLink(any(), any(), any());
        verify(expiration, never()).beginClosing(any(), any(), any());
        verify(expiration, never()).finishClosing(any(), any(), any());
        verify(expiration, never()).grantRecovery(any(), any(), any(), any());
    }

    @Test
    void mapsTheOwnedChildThroughTheExistingDtoFactory() {
        var home = service.getHome(SESSION, CHILD, SESSION_ID);

        assertThat(home.child().childId()).isEqualTo(CHILD);
        assertThat(home.child().name()).isEqualTo("가나");
        assertThat(home.child().nickname()).isEqualTo("별이");
        assertThat(home.child().characterId()).isEqualTo("test-character");
        assertThat(home.greeting()).isEqualTo("별이, 오늘도 반가워!");
        assertThat(home.joinedAt()).isEqualTo(CONTEXT.createdAt());
        assertThat(home.daysTogether()).isEqualTo(3);
        assertThat(home.availability().serverTime()).isEqualTo(NOW);
        assertThat(home.availability().canEnter()).isTrue();
        assertThat(home.activeConversationId()).isNull();
        verifyNoInteractions(expiration, closure);
    }

    @Test
    void checksContextAndOwnershipBeforeProfileAndConversationAndLocksTurnsBeforeLinks() {
        when(conversations.findUnendedForUpdate(CHILD)).thenReturn(Optional.of(active()));
        when(conversations.hasLinkForUpdate(SESSION.securityContextId(), CONVERSATION)).thenReturn(true);

        service.getHome(SESSION, CHILD, SESSION_ID);

        var order = inOrder(security, children, conversations, expiration, authentication);
        order.verify(security).requireCurrentContextForUpdate(SESSION.accountId(), SESSION.securityContextId());
        order.verify(children).requireChildAccessForUpdate(eq(SESSION.accountId()), eq(CHILD), any(Runnable.class));
        order.verify(children).getChildContext(CHILD);
        order.verify(conversations).findUnendedForUpdate(CHILD);
        order.verify(security).requireCurrentContextAfterLock(SESSION.accountId(), SESSION.securityContextId());
        order.verify(authentication).requireCurrentStoredSessionCheckedAt(SESSION_ID, SESSION);
        order.verify(expiration).lockProcessingTurns(CONVERSATION);
        order.verify(security).requireCurrentContextAfterLock(SESSION.accountId(), SESSION.securityContextId());
        order.verify(authentication).requireCurrentStoredSessionCheckedAt(SESSION_ID, SESSION);
        order.verify(conversations).hasLinkForUpdate(SESSION.securityContextId(), CONVERSATION);
        order.verify(security).requireCurrentContextAfterLock(SESSION.accountId(), SESSION.securityContextId());
        order.verify(authentication).requireCurrentStoredSessionCheckedAt(SESSION_ID, SESSION);
        order.verify(expiration).expireProcessing(CONVERSATION, NOW);
        verify(security, times(1)).requireCurrentContextForUpdate(SESSION.accountId(), SESSION.securityContextId());
        verify(security, times(4)).requireCurrentContextAfterLock(SESSION.accountId(), SESSION.securityContextId());
        verify(conversations, never()).currentTime();
    }

    /** 문맥 무효와 저장소 장애가 겹쳐도 이전과 같이 문맥의 401을 먼저 반환한다. */
    @Test
    void invalidContextStillPrecedesStoredSessionUnavailability() {
        doThrow(new InsufficientAuthenticationException("로그인이 필요합니다."))
                .when(security).requireCurrentContextAfterLock(SESSION.accountId(), SESSION.securityContextId());
        when(authentication.requireCurrentStoredSessionCheckedAt(SESSION_ID, SESSION))
                .thenThrow(new AuthStateUnavailableException());

        assertThatThrownBy(() -> service.getHome(SESSION, CHILD, SESSION_ID))
                .isInstanceOf(InsufficientAuthenticationException.class);
        verify(authentication, never()).requireCurrentStoredSessionCheckedAt(any(), any());
        verifyNoInteractions(expiration, closure);
    }

    @Test
    void invalidLoginCannotReadOrCleanAnotherResource() {
        var denied = new InsufficientAuthenticationException("로그인이 필요합니다.");
        doThrow(denied).when(security).requireCurrentContextForUpdate(SESSION.accountId(), SESSION.securityContextId());

        assertThatThrownBy(() -> service.getHome(SESSION, CHILD, SESSION_ID)).isSameAs(denied);

        verifyNoInteractions(children, conversations, expiration, closure);
    }

    @Test
    void missingOrUnownedChildStopsBeforeContextAndConversationReads() {
        var denied = ChildException.notFound();
        doThrow(denied).when(children).requireChildAccessForUpdate(eq(SESSION.accountId()), eq(CHILD), any(Runnable.class));

        assertThatThrownBy(() -> service.getHome(SESSION, CHILD, SESSION_ID)).isSameAs(denied);

        verify(children, never()).getChildContext(any());
        verifyNoInteractions(conversations, expiration, closure);
    }

    @Test
    void rechecksLoginAfterWaitingForChildAndConversationLocksBeforeCleanup() {
        when(conversations.findUnendedForUpdate(CHILD)).thenReturn(Optional.of(closing()));
        doThrow(new InsufficientAuthenticationException("로그인이 필요합니다."))
                .when(security).requireCurrentContextAfterLock(SESSION.accountId(), SESSION.securityContextId());

        assertThatThrownBy(() -> service.getHome(SESSION, CHILD, SESSION_ID)).isInstanceOf(InsufficientAuthenticationException.class);

        verifyNoInteractions(expiration, closure);
        verify(conversations, never()).hasLinkForUpdate(any(), any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void exposesTodaysActiveIdOnlyForTheCurrentContextLink(boolean linked) {
        when(conversations.findUnendedForUpdate(CHILD)).thenReturn(Optional.of(active()));
        when(conversations.hasLinkForUpdate(SESSION.securityContextId(), CONVERSATION)).thenReturn(linked);

        var home = service.getHome(SESSION, CHILD, SESSION_ID);

        assertThat(home.activeConversationId()).isEqualTo(linked ? CONVERSATION : null);
        assertThat(home.availability().canEnter()).isTrue();
        assertThat(home.availability().reason()).isNull();
        verify(conversations).hasLinkForUpdate(SESSION.securityContextId(), CONVERSATION);
        verify(expiration).lockProcessingTurns(CONVERSATION);
        verify(expiration).expireProcessing(CONVERSATION, NOW);
        verifyNoMoreInteractions(expiration);
        verifyNoInteractions(closure);
    }

    /** 연결 잠금 대기 뒤의 판정 시각까지 도달한 만료를 같은 Home 시각으로 처리한다. */
    @Test
    void activeExpirationUsesTheFinalTimeAfterTheLinkWait() {
        var deadline = NOW.plusNanos(123_456_000);
        when(conversations.findUnendedForUpdate(CHILD)).thenReturn(Optional.of(active()));
        when(conversations.hasLinkForUpdate(SESSION.securityContextId(), CONVERSATION)).thenAnswer(_ -> {
            when(authentication.requireCurrentStoredSessionCheckedAt(SESSION_ID, SESSION)).thenReturn(deadline);
            return true;
        });

        var home = service.getHome(SESSION, CHILD, SESSION_ID);

        assertThat(home.availability().serverTime()).isEqualTo(deadline.truncatedTo(java.time.temporal.ChronoUnit.SECONDS));
        assertThat(home.activeConversationId()).isEqualTo(CONVERSATION);
        verify(expiration).expireProcessing(CONVERSATION, deadline);
        verifyNoInteractions(closure);
    }

    /** 연결을 확인했더라도 정리 후 CLOSING·ENDED에는 ACTIVE ID를 반환하지 않는다. */
    @ParameterizedTest
    @ValueSource(strings = {"CLOSING", "ENDED"})
    void rechecksTheReloadedConversationBeforePublishingAnActiveId(String status) {
        when(conversations.findUnendedForUpdate(CHILD)).thenReturn(Optional.of(active()))
                .thenReturn(status.equals("CLOSING") ? Optional.of(closing()) : Optional.empty());
        when(conversations.hasLinkForUpdate(SESSION.securityContextId(), CONVERSATION)).thenReturn(true);

        var home = service.getHome(SESSION, CHILD, SESSION_ID);

        assertThat(home.activeConversationId()).isNull();
        assertThat(home.availability().canEnter()).isEqualTo(status.equals("ENDED"));
        verify(expiration).expireProcessing(CONVERSATION, NOW);
    }

    @Test
    void usesTheKstServiceDateWhenTheDatabaseClockHasAUtcOffset() {
        when(authentication.requireCurrentStoredSessionCheckedAt(SESSION_ID, SESSION)).thenReturn(OffsetDateTime.parse("2026-10-02T23:00:00Z"));
        when(conversations.findUnendedForUpdate(CHILD)).thenReturn(Optional.of(active()));
        when(conversations.hasLinkForUpdate(SESSION.securityContextId(), CONVERSATION)).thenReturn(true);

        var home = service.getHome(SESSION, CHILD, SESSION_ID);

        assertThat(home.activeConversationId()).isEqualTo(CONVERSATION);
        assertThat(home.availability().serverTime()).isEqualTo(OffsetDateTime.parse("2026-10-03T08:00:00+09:00"));
    }

    @Test
    void doesNotExposeAnActiveIdFromADifferentServiceDate() {
        var future = new StoredConversation(CONVERSATION, "ACTIVE", NOW.plusDays(1),
                NOW.toLocalDate().plusDays(1), MIDNIGHT.plusDays(1));
        when(conversations.findUnendedForUpdate(CHILD)).thenReturn(Optional.of(future));

        assertThat(service.getHome(SESSION, CHILD, SESSION_ID).activeConversationId()).isNull();

        verify(conversations, never()).hasLinkForUpdate(any(), any());
    }

    @Test
    void keepsClosingWhenTheCoordinatorStillFindsPendingWorkWithoutExpiringTwice() {
        when(conversations.findUnendedForUpdate(CHILD)).thenReturn(Optional.of(closing()));

        var home = service.getHome(SESSION, CHILD, SESSION_ID);

        assertThat(home.availability().canEnter()).isFalse();
        assertThat(home.availability().reason()).isEqualTo("CONVERSATION_CLOSING");
        assertThat(home.activeConversationId()).isNull();
        verify(closure).reconcile(eq(SESSION.accountId()), eq(CHILD), eq(CONVERSATION), eq(Trigger.OBSERVE), any(Runnable.class));
        verifyNoMoreInteractions(closure);
        verifyNoInteractions(expiration);
        verify(conversations, never()).hasLinkForUpdate(any(), any());
    }

    @Test
    void reloadsAfterTheCoordinatorFinishesClosingInsteadOfInferringCompletion() {
        when(conversations.findUnendedForUpdate(CHILD)).thenReturn(Optional.of(closing())).thenReturn(Optional.empty());

        var home = service.getHome(SESSION, CHILD, SESSION_ID);

        assertThat(home.availability().canEnter()).isTrue();
        assertThat(home.availability().reason()).isNull();
        assertThat(home.activeConversationId()).isNull();
        verify(closure).reconcile(eq(SESSION.accountId()), eq(CHILD), eq(CONVERSATION), eq(Trigger.OBSERVE), any(Runnable.class));
        verifyNoInteractions(expiration);
    }

    @Test
    void endedRecordsExcludedByTheUnendedQueryDoNotBlockEntry() {
        // 기존 SQL은 ACTIVE/CLOSING만 반환하므로 ENDED만 남은 경우 조회 결과는 비어 있다.
        assertThat(service.getHome(SESSION, CHILD, SESSION_ID).availability().canEnter()).isTrue();

        verifyNoInteractions(expiration, closure);
        verify(conversations, never()).findRequestForUpdate(any(), any());
        verify(conversations, never()).hasLinkForUpdate(any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"00:00:00", "07:59:59"})
    void outsideHoursTakePriorityEvenWhenClosingRemains(String time) {
        when(authentication.requireCurrentStoredSessionCheckedAt(SESSION_ID, SESSION)).thenReturn(OffsetDateTime.parse("2026-10-03T" + time + "+09:00"));
        when(conversations.currentTime()).thenReturn(OffsetDateTime.parse("2026-10-03T" + time + "+09:00"));
        when(conversations.findUnendedForUpdate(CHILD)).thenReturn(Optional.of(closing()));

        var home = service.getHome(SESSION, CHILD, SESSION_ID);

        assertThat(home.availability().reason()).isEqualTo("OUTSIDE_SERVICE_HOURS");
        assertThat(home.availability().canEnter()).isFalse();
        assertThat(home.availability().nextOpensAt()).isEqualTo(OffsetDateTime.parse("2026-10-03T08:00:00+09:00"));
        assertThat(home.activeConversationId()).isNull();
        verify(closure).reconcile(eq(SESSION.accountId()), eq(CHILD), eq(CONVERSATION), eq(Trigger.OBSERVE), any(Runnable.class));
        verifyNoInteractions(expiration);
        verify(conversations, never()).hasLinkForUpdate(any(), any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void delegatesPreviousDatesActiveToTheCoordinatorAndUsesTheReloadedState(boolean stillClosing) {
        var previous = new StoredConversation(CONVERSATION, "ACTIVE", NOW.minusDays(1),
                NOW.toLocalDate().minusDays(1), MIDNIGHT.minusDays(1));
        when(conversations.findUnendedForUpdate(CHILD)).thenReturn(Optional.of(previous))
                .thenReturn(stillClosing ? Optional.of(closing()) : Optional.empty());

        var home = service.getHome(SESSION, CHILD, SESSION_ID);

        assertThat(home.availability().canEnter()).isEqualTo(!stillClosing);
        assertThat(home.availability().reason()).isEqualTo(stillClosing ? "CONVERSATION_CLOSING" : null);
        assertThat(home.activeConversationId()).isNull();
        verify(closure).reconcile(eq(SESSION.accountId()), eq(CHILD), eq(CONVERSATION), eq(Trigger.OBSERVE), any(Runnable.class));
        verifyNoMoreInteractions(closure);
        verifyNoInteractions(expiration);
    }

    @Test
    void crossingMidnightWhileWaitingForTurnLocksUsesOnlyTheCoordinatorExpiration() {
        var before = MIDNIGHT.minusNanos(1_000);
        when(authentication.requireCurrentStoredSessionCheckedAt(SESSION_ID, SESSION)).thenReturn(before, MIDNIGHT);
        when(conversations.currentTime()).thenReturn(MIDNIGHT);
        when(conversations.findUnendedForUpdate(CHILD)).thenReturn(Optional.of(active())).thenReturn(Optional.of(closing()));

        var home = service.getHome(SESSION, CHILD, SESSION_ID);

        assertThat(home.availability().reason()).isEqualTo("OUTSIDE_SERVICE_HOURS");
        assertThat(home.activeConversationId()).isNull();
        verify(expiration).lockProcessingTurns(CONVERSATION);
        verify(expiration, never()).expireProcessing(any(), any());
        verify(closure).reconcile(eq(SESSION.accountId()), eq(CHILD), eq(CONVERSATION), eq(Trigger.OBSERVE), any(Runnable.class));
        verify(conversations, never()).hasLinkForUpdate(any(), any());
    }

    @Test
    void crossingMidnightWhileWaitingForTheLinkDiscardsTheIdAndObservesTheBoundary() {
        var before = MIDNIGHT.minusNanos(1_000);
        when(authentication.requireCurrentStoredSessionCheckedAt(SESSION_ID, SESSION)).thenReturn(before);
        when(conversations.currentTime()).thenReturn(MIDNIGHT);
        when(conversations.findUnendedForUpdate(CHILD))
                .thenReturn(Optional.of(active())).thenReturn(Optional.of(closing()));
        when(conversations.hasLinkForUpdate(SESSION.securityContextId(), CONVERSATION)).thenAnswer(_ -> {
            when(authentication.requireCurrentStoredSessionCheckedAt(SESSION_ID, SESSION)).thenReturn(MIDNIGHT);
            return true;
        });

        var home = service.getHome(SESSION, CHILD, SESSION_ID);

        assertThat(home.availability().serverTime()).isEqualTo(MIDNIGHT);
        assertThat(home.availability().reason()).isEqualTo("OUTSIDE_SERVICE_HOURS");
        assertThat(home.activeConversationId()).isNull();
        var order = inOrder(expiration, conversations, closure);
        order.verify(expiration).lockProcessingTurns(CONVERSATION);
        order.verify(conversations).hasLinkForUpdate(SESSION.securityContextId(), CONVERSATION);
        order.verify(closure).reconcile(eq(SESSION.accountId()), eq(CHILD), eq(CONVERSATION), eq(Trigger.OBSERVE), any(Runnable.class));
        verify(expiration, never()).expireProcessing(any(), any());
        verifyNoMoreInteractions(closure);
    }

    @Test
    void doesNotPublishACandidateThatNoLongerMatchesTheFinalServiceDate() {
        when(conversations.findUnendedForUpdate(CHILD)).thenReturn(Optional.of(active()));
        when(conversations.hasLinkForUpdate(SESSION.securityContextId(), CONVERSATION)).thenAnswer(_ -> {
            when(authentication.requireCurrentStoredSessionCheckedAt(SESSION_ID, SESSION)).thenReturn(NOW.minusDays(1));
            return true;
        });

        var home = service.getHome(SESSION, CHILD, SESSION_ID);

        assertThat(home.availability().serviceDate()).isEqualTo(LocalDate.of(2026, 10, 2));
        assertThat(home.activeConversationId()).isNull();
    }

    @Test
    void finalLoginCheckRejectsAContextThatExpiresWhileWaitingForTheLink() {
        when(conversations.findUnendedForUpdate(CHILD)).thenReturn(Optional.of(active()));
        var invalid = new AtomicBoolean();
        doAnswer(_ -> {
            if (invalid.get()) {
                throw new InsufficientAuthenticationException("로그인이 필요합니다.");
            }
            return null;
        }).when(security).requireCurrentContextAfterLock(SESSION.accountId(), SESSION.securityContextId());
        when(conversations.hasLinkForUpdate(SESSION.securityContextId(), CONVERSATION)).thenAnswer(_ -> {
            invalid.set(true);
            return true;
        });

        assertThatThrownBy(() -> service.getHome(SESSION, CHILD, SESSION_ID)).isInstanceOf(InsufficientAuthenticationException.class);
    }

    @Test
    void usesTheFinalDatabaseTimeWhenTheClockCrossesOpeningDuringTheRequest() {
        when(authentication.requireCurrentStoredSessionCheckedAt(SESSION_ID, SESSION)).thenReturn(OffsetDateTime.parse("2026-10-03T07:59:59+09:00"),
                OffsetDateTime.parse("2026-10-03T08:00:00+09:00"));

        var home = service.getHome(SESSION, CHILD, SESSION_ID);

        assertThat(home.availability().canEnter()).isTrue();
        assertThat(home.availability().serverTime()).isEqualTo(OffsetDateTime.parse("2026-10-03T08:00:00+09:00"));
    }

    @Test
    void propagatesCoordinatorStorageFailureWithoutReadingALinkOrMakingADto() {
        when(conversations.findUnendedForUpdate(CHILD)).thenReturn(Optional.of(closing()));
        var failure = new ConversationException(new IllegalStateException("합성 저장 실패"));
        when(closure.reconcile(eq(SESSION.accountId()), eq(CHILD), eq(CONVERSATION), eq(Trigger.OBSERVE), any(Runnable.class))).thenThrow(failure);

        assertThatThrownBy(() -> service.getHome(SESSION, CHILD, SESSION_ID)).isSameAs(failure);

        verifyNoInteractions(expiration);
        verify(conversations, never()).hasLinkForUpdate(any(), any());
    }

    @Test
    void springProxyStartsAWritableTransactionAndCommitsSuccessfulObservation() {
        var transactions = mock(PlatformTransactionManager.class);
        var status = mock(TransactionStatus.class);
        when(transactions.getTransaction(any())).thenReturn(status);

        transactional(transactions).getHome(SESSION, CHILD, SESSION_ID);

        var definition = ArgumentCaptor.forClass(TransactionDefinition.class);
        verify(transactions).getTransaction(definition.capture());
        assertThat(definition.getValue().isReadOnly()).isFalse();
        assertThat(definition.getValue().getPropagationBehavior()).isEqualTo(TransactionDefinition.PROPAGATION_REQUIRED);
        verify(transactions).commit(status);
        verify(transactions, never()).rollback(any());
    }

    @Test
    void springProxyRollsBackCleanupWhenTheFinalContextCheckFails() {
        var transactions = mock(PlatformTransactionManager.class);
        var status = mock(TransactionStatus.class);
        when(transactions.getTransaction(any())).thenReturn(status);
        when(conversations.findUnendedForUpdate(CHILD)).thenReturn(Optional.of(closing()));
        var invalid = new AtomicBoolean();
        doAnswer(_ -> {
            if (invalid.get()) {
                throw new InsufficientAuthenticationException("로그인이 필요합니다.");
            }
            return null;
        }).when(security).requireCurrentContextAfterLock(SESSION.accountId(), SESSION.securityContextId());
        when(closure.reconcile(eq(SESSION.accountId()), eq(CHILD), eq(CONVERSATION), eq(Trigger.OBSERVE), any(Runnable.class))).thenAnswer(_ -> {
            invalid.set(true);
            return new ClosureResult(null, true, NOW);
        });

        assertThatThrownBy(() -> transactional(transactions).getHome(SESSION, CHILD, SESSION_ID))
                .isInstanceOf(InsufficientAuthenticationException.class);

        verify(transactions).rollback(status);
        verify(transactions, never()).commit(any());
    }

    /** 실제 DB 없이 Spring의 애노테이션 기반 Tx 적용·예외 전파만 검증한다. */
    private ChildHomeService transactional(PlatformTransactionManager transactions) {
        var interceptor = new TransactionInterceptor();
        interceptor.setTransactionManager(transactions);
        interceptor.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
        var proxy = new ProxyFactory(service);
        proxy.addAdvice(interceptor);
        return (ChildHomeService) proxy.getProxy();
    }

    /** 시작 키·발화·연결을 새로 만들지 않는 조회 상태만 제공한다. */
    private static StoredConversation active() {
        return new StoredConversation(CONVERSATION, "ACTIVE", NOW.withHour(8), NOW.toLocalDate(), MIDNIGHT);
    }

    private static StoredConversation closing() {
        return new StoredConversation(CONVERSATION, "CLOSING", NOW.withHour(8), NOW.toLocalDate(), MIDNIGHT);
    }
}
