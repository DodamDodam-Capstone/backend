package com.dodamdodam.backend.conversation.application;

import com.dodamdodam.backend.auth.session.AuthenticatedSession;
import com.dodamdodam.backend.auth.session.AuthenticatedSessionService;
import com.dodamdodam.backend.auth.session.SessionSecurityRepository;
import com.dodamdodam.backend.child.application.ChildService;
import com.dodamdodam.backend.child.exception.ChildException;
import com.dodamdodam.backend.conversation.domain.ConversationServiceHours;
import com.dodamdodam.backend.conversation.dto.ResumeConversationResult;
import com.dodamdodam.backend.conversation.exception.ConversationException;
import com.dodamdodam.backend.conversation.infrastructure.ConversationRepository;
import com.dodamdodam.backend.conversation.infrastructure.ConversationRepository.StoredConversation;
import com.dodamdodam.backend.conversation.infrastructure.ConversationTurnRepository;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ConversationResumeService {

    private final SessionSecurityRepository security;
    private final AuthenticatedSessionService authentication;
    private final ChildService children;
    private final ConversationRepository repository;
    private final ConversationTurnRepository turns;

    public ConversationResumeService(
            SessionSecurityRepository security,
            AuthenticatedSessionService authentication,
            ChildService children,
            ConversationRepository repository,
            ConversationTurnRepository turns) {
        this.security = security;
        this.authentication = authentication;
        this.children = children;
        this.repository = repository;
        this.turns = turns;
    }

    /** 당일 ACTIVE 대화의 전체 발화를 복원하고 현재 로그인 문맥을 연결한다. */
    @Transactional
    public ResumeConversationResult resume(
            AuthenticatedSession session,
            UUID childId,
            UUID conversationId,
            String sessionId) {

        var conversation = lockConversation(
                session,
                childId,
                conversationId,
                sessionId
        );

        requireResumable(session, sessionId, conversation);

        var conversationTurns = turns.listResumeTurns(conversationId);

        var result = ResumeConversationResult.from(
                conversation.startResult(),
                conversationTurns
        );

        var linked = repository.hasLinkForUpdate(
                session.securityContextId(),
                conversationId
        );

        // 발화 조회와 연결 잠금 대기 중 만료되거나 자정이 지났는지 확인한다.
        var boundAt = requireResumable(session, sessionId, conversation);

        if (!linked) {
            repository.ensureResumeLink(
                    session.securityContextId(),
                    conversationId,
                    boundAt
            );

            // 연결 저장 도중 자정이나 인증 만료에 도달하면 신규 연결을 롤백한다.
            requireResumable(session, sessionId, conversation);
        }

        return result;
    }

    /** 응답 전송 직전에 로그인·대화 상태와 기존 연결을 재검증한다. */
    @Transactional
    public void verifyResumeResponse(
            AuthenticatedSession session,
            UUID childId,
            UUID conversationId,
            String sessionId) {

        var conversation = lockConversation(
                session,
                childId,
                conversationId,
                sessionId
        );

        requireResumable(session, sessionId, conversation);

        var linked = repository.hasLinkForUpdate(
                session.securityContextId(),
                conversationId
        );

        // 연결 잠금 대기 중 발생한 세션 만료와 자정 도달을 다시 확인한다.
        requireResumable(session, sessionId, conversation);

        if (!linked) {
            throw ConversationException.childSessionRequired();
        }
    }

    /** 계정·보안 문맥·자녀·대화 순서로 잠그고 대화 소속을 확인한다. */
    private StoredConversation lockConversation(
            AuthenticatedSession session,
            UUID childId,
            UUID conversationId,
            String sessionId) {
        security.requireCurrentContextForUpdate(
                session.accountId(),
                session.securityContextId()
        );

        // 잠금 대기 중 저장 세션이 삭제되면 자녀·대화의 미존재보다 인증 실패를 우선한다.
        Runnable recheck = () -> authentication.requireCurrentStoredSession(sessionId, session);
        children.requireChildAccessForUpdate(session.accountId(), childId, recheck);
        return repository.findForUpdate(childId, conversationId).orElseThrow(() -> {
            recheck.run();
            return ChildException.notFound();
        });
    }

    /** 동일 트랜잭션에서 잠근 로그인 문맥과 대화의 이어하기 가능 상태를 다시 확인한다. */
    private OffsetDateTime requireResumable(
            AuthenticatedSession session,
            String sessionId,
            StoredConversation conversation) {

        security.requireCurrentContextAfterLock(
                session.accountId(),
                session.securityContextId()
        );

        authentication.requireCurrentStoredSession(sessionId, session);

        var checkedAt = repository.currentTime();
        var window = ConversationServiceHours.requireOpen(checkedAt);

        if ("ENDED".equals(conversation.status())) {
            throw ConversationException.ended();
        }

        if (!"ACTIVE".equals(conversation.status())
                || !window.serviceDate().equals(conversation.serviceDate())
                || !checkedAt.isBefore(conversation.scheduledEndAt())) {
            throw ConversationException.closing();
        }

        return checkedAt;
    }
}
