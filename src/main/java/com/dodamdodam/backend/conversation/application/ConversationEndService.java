package com.dodamdodam.backend.conversation.application;

import com.dodamdodam.backend.auth.session.AuthenticatedSession;
import com.dodamdodam.backend.auth.session.AuthenticatedSessionService;
import com.dodamdodam.backend.auth.session.SessionSecurityRepository;
import com.dodamdodam.backend.child.application.ChildService;
import com.dodamdodam.backend.child.exception.ChildException;
import com.dodamdodam.backend.conversation.application.ConversationClosureCoordinator.Trigger;
import com.dodamdodam.backend.conversation.dto.EndConversationResult;
import com.dodamdodam.backend.conversation.exception.ConversationException;
import com.dodamdodam.backend.conversation.infrastructure.ConversationClosureRepository;
import com.dodamdodam.backend.conversation.infrastructure.ConversationClosureRepository.ClosureState;
import com.dodamdodam.backend.conversation.infrastructure.ConversationRepository;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ConversationEndService {

    private final SessionSecurityRepository security;
    private final AuthenticatedSessionService authentication;
    private final ChildService children;
    private final ConversationClosureRepository closureRepository;
    private final ConversationClosureCoordinator coordinator;
    private final ConversationRepository repository;

    /** 종료 요청과 결과 재확인에 필요한 인증·소유권·종료 처리 의존성을 주입한다. */
    public ConversationEndService(
            SessionSecurityRepository security,
            AuthenticatedSessionService authentication,
            ChildService children,
            ConversationClosureRepository closureRepository,
            ConversationClosureCoordinator coordinator,
            ConversationRepository repository) {
        this.security = security;
        this.authentication = authentication;
        this.children = children;
        this.closureRepository = closureRepository;
        this.coordinator = coordinator;
        this.repository = repository;
    }

    /** 기존 연결을 확인하고 종료 접수와 최종 권한 검사를 같은 트랜잭션에서 처리한다. */
    @Transactional
    public EndConversationResult end(
            AuthenticatedSession session,
            UUID childId,
            UUID conversationId,
            String sessionId) {
        lockConversation(session, childId, conversationId, sessionId);

        if (!closureRepository.hasEndLink(session.securityContextId(), conversationId)) {
            throw ConversationException.childSessionRequired();
        }

        var result = coordinator.reconcile(
                session.accountId(),
                childId,
                conversationId,
                Trigger.REQUEST_END,
                () -> requireCurrent(session, sessionId)
        );

        requireEndAccess(session, sessionId, result.state());
        return EndConversationResult.from(result.state());
    }

    /** 응답 전송 직전에 로그인과 연결 권한을 다시 확인하고 현재 종료 상태를 반환한다. */
    @Transactional
    public EndConversationResult currentReceipt(
            AuthenticatedSession session,
            UUID childId,
            UUID conversationId,
            String sessionId) {
        var state = lockConversation(session, childId, conversationId, sessionId);
        requireEndAccess(session, sessionId, state);
        return EndConversationResult.from(state);
    }

    /** 계정·보안 문맥·아이·대화 순서로 잠그고 대화가 해당 아이에게 속하는지 확인한다. */
    private ClosureState lockConversation(
            AuthenticatedSession session,
            UUID childId,
            UUID conversationId,
            String sessionId) {
        security.requireCurrentContextForUpdate(
                session.accountId(),
                session.securityContextId()
        );

        try {
            children.requireChildAccessForUpdate(session.accountId(), childId);
        } catch (ChildException failure) {
            // 잠금 대기 중 세션이 무효화되었다면 미소유·미존재 응답보다 인증 오류를 우선한다.
            if ("RESOURCE_NOT_FOUND".equals(failure.code())) {
                requireCurrent(session, sessionId);
            }
            throw failure;
        }

        var state = closureRepository.findForUpdate(childId, conversationId);
        requireCurrent(session, sessionId);
        return state.orElseThrow(ChildException::notFound);
    }

    /** 잠금 대기 중 로그인 문맥과 저장 세션이 무효화되었는지 다시 확인한다. */
    private void requireCurrent(
            AuthenticatedSession session,
            String sessionId) {
        security.requireCurrentContextAfterLock(
                session.accountId(),
                session.securityContextId()
        );

        authentication.requireCurrentStoredSession(sessionId, session);
    }

    /** 종료 요청 전부터 연결된 로그인만 허용하고, 종료 완료 후에는 저장된 복구 기한도 확인한다. */
    private void requireEndAccess(
            AuthenticatedSession session,
            String sessionId,
            ClosureState state) {
        var endLink = closureRepository.findEndLinkForUpdate(
                session.securityContextId(),
                state.conversationId()
        );

        // 연결 잠금을 기다리는 동안 로그인이 무효화됐다면 권한 오류보다 먼저 처리한다.
        requireCurrent(session, sessionId);
        var now = repository.currentTime();

        if (state.endRequestedAt() == null) {
            throw new IllegalStateException("종료 요청 시각이 없는 대화입니다.");
        }

        var link = endLink.orElseThrow(ConversationException::childSessionRequired);
        if (!link.boundAt().isBefore(state.endRequestedAt())) {
            throw ConversationException.childSessionRequired();
        }

        if ("ENDED".equals(state.status())
                && (link.endRecoveryUntil() == null || !now.isBefore(link.endRecoveryUntil()))) {
            throw ConversationException.childSessionRequired();
        }
    }
}
