package com.dodamdodam.backend.home.application;

import com.dodamdodam.backend.auth.session.AuthenticatedSession;
import com.dodamdodam.backend.auth.session.AuthenticatedSessionService;
import com.dodamdodam.backend.auth.session.SessionSecurityRepository;
import com.dodamdodam.backend.child.application.ChildService;
import com.dodamdodam.backend.conversation.application.ConversationClosureCoordinator;
import com.dodamdodam.backend.conversation.application.ConversationClosureCoordinator.Trigger;
import com.dodamdodam.backend.conversation.domain.ConversationServiceHours;
import com.dodamdodam.backend.conversation.infrastructure.ConversationClosureRepository;
import com.dodamdodam.backend.conversation.infrastructure.ConversationRepository;
import com.dodamdodam.backend.conversation.infrastructure.ConversationRepository.StoredConversation;
import com.dodamdodam.backend.home.dto.ChildHome;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ChildHomeService {

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private final SessionSecurityRepository security;
    private final AuthenticatedSessionService authentication;
    private final ChildService children;
    private final ConversationRepository conversations;
    private final ConversationClosureRepository expiration;
    private final ConversationClosureCoordinator closure;

    /** 기존 접근 검사·대화 조회·조건부 정리만 재사용한다. */
    public ChildHomeService(SessionSecurityRepository security, ChildService children, ConversationRepository conversations,
            ConversationClosureRepository expiration, ConversationClosureCoordinator closure,
            AuthenticatedSessionService authentication) {
        this.security = security;
        this.authentication = authentication;
        this.children = children;
        this.conversations = conversations;
        this.expiration = expiration;
        this.closure = closure;
    }

    /** 현재 로그인 문맥과 소유 아이를 검증하고 필요한 기존 정리까지 같은 쓰기 가능 Tx에서 수행한다. */
    @Transactional
    public ChildHome getHome(AuthenticatedSession session, UUID childId, String sessionId) {
        // 계정→보안 문맥→아이→대화→발화→연결 순서로 필요한 행만 잠근다.
        security.requireCurrentContextForUpdate(session.accountId(), session.securityContextId());
        children.requireChildAccessForUpdate(session.accountId(), childId, () -> requireCurrentSession(session, sessionId));
        var context = children.getChildContext(childId);
        var unended = conversations.findUnendedForUpdate(childId);
        var checkedAt = checkedTime(session, sessionId);
        boolean linked = false;
        if (unended.isPresent()) {
            var conversation = unended.orElseThrow();
            if ("ACTIVE".equals(conversation.status()) && checkedAt.isBefore(conversation.scheduledEndAt())) {
                expiration.lockProcessingTurns(conversation.conversationId());
                checkedAt = checkedTime(session, sessionId);
                if (isAccessibleActive(conversation, checkedAt)) {
                    linked = conversations.hasLinkForUpdate(session.securityContextId(), conversation.conversationId());
                }
                // 발화→현재 연결 잠금 뒤의 같은 시각으로 만료·자정·응답을 판정한다.
                checkedAt = checkedTime(session, sessionId);
            }
            checkedAt = settle(session, childId, conversation, checkedAt, sessionId);
            // 대화 잠금은 이미 보유하며 조정기가 확정한 상태만 다시 읽는다.
            unended = conversations.findUnendedForUpdate(childId);
        } else {
            checkedAt = checkedTime(session, sessionId);
        }

        // 마지막 인증은 생략하지 않되 정리와 맞춘 업무 판정 시각은 갱신하지 않는다.
        requireCurrentSession(session, sessionId);
        UUID activeId = linked && unended.isPresent() && isAccessibleActive(unended.orElseThrow(), checkedAt)
                ? unended.orElseThrow().conversationId() : null;
        boolean closing = unended.isPresent() && "CLOSING".equals(unended.orElseThrow().status());
        return ChildHome.from(context, checkedAt, activeId, closing);
    }

    /** ACTIVE는 발화·현재 연결 잠금 후 전달한 시각으로 한 번 정리하고 조정기의 실제 판정 시각은 보존한다. */
    private OffsetDateTime settle(AuthenticatedSession session, UUID childId, StoredConversation conversation, OffsetDateTime checkedAt,
            String sessionId) {
        if ("CLOSING".equals(conversation.status()) || !checkedAt.isBefore(conversation.scheduledEndAt())) {
            return reconcile(session, childId, conversation.conversationId(), sessionId);
        }
        if ("ACTIVE".equals(conversation.status())) {
            expiration.expireProcessing(conversation.conversationId(), checkedAt);
        }
        return checkedAt;
    }

    /** 잠금 대기 뒤 저장 세션까지 검증한 문맥 SQL의 시각을 업무 판정에 재사용한다. */
    private OffsetDateTime checkedTime(AuthenticatedSession session, String sessionId) {
        return requireCurrentSession(session, sessionId);
    }

    /** 최초와 동일한 ID의 잠금을 보유한 Tx에서 재검사하며 마지막 호출의 반환 시각은 사용하지 않는다. */
    private OffsetDateTime requireCurrentSession(AuthenticatedSession session, String sessionId) {
        // 문맥 무효가 저장 세션 조회 장애보다 먼저 401이 되는 기존 순서를 유지한다.
        security.requireCurrentContextAfterLock(session.accountId(), session.securityContextId());
        return authentication.requireCurrentStoredSessionCheckedAt(sessionId, session);
    }

    /** 조정기 내부의 추가 잠금 대기 뒤에도 같은 업무 Tx에서 인증을 재검사한다. */
    private OffsetDateTime reconcile(AuthenticatedSession session, UUID childId, UUID conversationId, String sessionId) {
        return closure.reconcile(session.accountId(), childId, conversationId, Trigger.OBSERVE,
                () -> authentication.requireCurrentStoredSession(sessionId, session)).checkedAt();
    }

    /** 당일 서비스 시간의 미종료 ACTIVE만 기존 세션 연결 확인 대상으로 삼는다. */
    private boolean isAccessibleActive(StoredConversation conversation, OffsetDateTime checkedAt) {
        return "ACTIVE".equals(conversation.status()) && ConversationServiceHours.isOpen(checkedAt)
                && conversation.serviceDate().equals(checkedAt.atZoneSameInstant(KST).toLocalDate())
                && checkedAt.isBefore(conversation.scheduledEndAt());
    }
}
