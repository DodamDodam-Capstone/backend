package com.dodamdodam.backend.conversation.application;

import com.dodamdodam.backend.auth.session.AuthenticatedSession;
import com.dodamdodam.backend.auth.session.AuthenticatedSessionService;
import com.dodamdodam.backend.auth.session.SessionSecurityRepository;
import com.dodamdodam.backend.conversation.exception.ConversationException;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

/** 시작 재전송과 발화가 자정을 넘기면 요청의 쓰기를 취소한 뒤 기존 대화만 정리한다. */
@Component
final class ConversationAccessTransaction {

    private final TransactionTemplate transaction;
    private final SessionSecurityRepository security;
    private final AuthenticatedSessionService authentication;
    private final ConversationClosureCoordinator closure;

    /** 접근 검사와 종료 조정은 동일한 트랜잭션 관리자를 사용한다. */
    ConversationAccessTransaction(PlatformTransactionManager transactions, SessionSecurityRepository security,
            AuthenticatedSessionService authentication, ConversationClosureCoordinator closure) {
        this.transaction = new TransactionTemplate(transactions);
        this.security = security;
        this.authentication = authentication;
        this.closure = closure;
    }

    /** 미커밋 발화와 연결 잠금을 남기지 않고 계정부터 다시 잠근다. 최초 거부는 정리 커밋 후 전달한다. */
    <T> @Nullable T execute(AuthenticatedSession session, @Nullable String sessionId, UUID childId, TransactionCallback<T> work) {
        try {
            return transaction.execute(work);
        }
        catch (MidnightReached boundary) {
            transaction.executeWithoutResult(_ -> {
                security.requireCurrentContextForUpdate(session.accountId(), session.securityContextId());
                var recheck = sessionCheckAfterLock(session, sessionId);
                closure.reconcile(session.accountId(), childId, boundary.conversationId,
                        ConversationClosureCoordinator.Trigger.OBSERVE, recheck);
                // 종료에 필요한 업무 잠금을 모두 잡은 뒤 저장 세션 삭제와 커밋 순서를 확정한다.
                if (sessionId != null) {
                    authentication.requireCurrentStoredSessionWithKeyShare(sessionId, session);
                }
                else {
                    recheck.run();
                }
            });
            throw boundary.rejection;
        }
    }

    /** 계정과 보안 문맥을 잠근 뒤 HTTP 요청이면 저장 세션까지 다시 확인한다. */
    Runnable sessionCheckAfterLock(AuthenticatedSession session, @Nullable String sessionId) {
        return sessionId == null
                ? () -> security.requireCurrentContextAfterLock(session.accountId(), session.securityContextId())
                : () -> authentication.requireCurrentStoredSession(sessionId, session);
    }

    /** 일반 시간외·수동 종료 거부와 구분해 실제 예정 종료에 도달한 대화만 조정한다. */
    static final class MidnightReached extends RuntimeException {
        private final UUID conversationId;
        private final ConversationException rejection;

        /** 최초 판정 시점의 오류를 종료 후에도 유지한다. */
        MidnightReached(UUID conversationId, ConversationException rejection) {
            super(rejection);
            this.conversationId = conversationId;
            this.rejection = rejection;
        }
    }
}
