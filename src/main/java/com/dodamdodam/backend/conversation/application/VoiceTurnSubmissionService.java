package com.dodamdodam.backend.conversation.application;

import com.dodamdodam.backend.auth.session.AuthenticatedSession;
import com.dodamdodam.backend.conversation.application.TurnAcceptanceService.Acceptance;
import com.dodamdodam.backend.conversation.application.TurnAcceptanceService.AcceptedTurn;
import com.dodamdodam.backend.conversation.dto.AiTurnMetadata;
import com.dodamdodam.backend.conversation.dto.AiTurnRequest;
import com.dodamdodam.backend.conversation.infrastructure.ConversationRepository;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 최초 접수 커밋 이후의 발화 요청을 연결한다. */
@Service
public class VoiceTurnSubmissionService {

    private static final Logger LOG = LoggerFactory.getLogger(VoiceTurnSubmissionService.class);
    private final TurnAcceptanceService acceptance;
    private final AiTurnContextService context;
    private final AiTurnGateway gateway;
    private final TurnResultService results;
    private final ConversationRepository conversations;

    /** 접수, 문맥 조회, AI 호출과 실패 정리가 각각의 경계를 유지하도록 연결한다. */
    public VoiceTurnSubmissionService(TurnAcceptanceService acceptance, AiTurnContextService context,
                                      AiTurnGateway gateway, TurnResultService results, ConversationRepository conversations) {
        this.acceptance = acceptance;
        this.context = context;
        this.gateway = gateway;
        this.results = results;
        this.conversations = conversations;
    }

    /** 저장 세션 재검사를 포함한 최초 접수 커밋에만 AI 호출을 허용한다. */
    @Transactional(propagation = Propagation.NEVER)
    public Acceptance submit(AuthenticatedSession session, String sessionId, UUID childId, UUID conversationId, UUID clientRequestId,
                             byte[] audio, Runnable validateNewAudio) {
        var accepted = acceptance.accept(session, sessionId, childId, conversationId, clientRequestId, audio, validateNewAudio);
        accepted.completionPermit().ifPresent(permit -> dispatch(accepted, permit, audio));
        return accepted;
    }

    /** 최신 문맥을 완전히 조회한 뒤 잠금과 DB 트랜잭션 없이 한 번만 요청한다. */
    private void dispatch(Acceptance accepted, AcceptedTurn permit, byte[] audio) {
        AiTurnMetadata metadata;
        try {
            metadata = context.read(accepted);
        }
        catch (RuntimeException failure) {
            // 조회 예외에는 DB 파라미터나 문서 값이 포함될 수 있어 원문을 기록하지 않는다.
            LOG.warn("발화 AI 문맥 조회 실패");
            fail(permit);
            return;
        }

        var request = new AiTurnRequest(audio, metadata);
        if (expireIfDue(accepted, permit)) {
            return;
        }

        boolean succeeded;
        try {
            var response = gateway.request(request);
            succeeded = response.getStatusCode().is2xxSuccessful();
            if (!succeeded) {
                LOG.warn("발화 AI 서버 응답 실패 (HTTP {})", response.getStatusCode().value());
            }
        }
        catch (RuntimeException failure) {
            LOG.warn("발화 AI 서버 호출 실패");
            fail(permit);
            return;
        }
        if (!succeeded) {
            fail(permit);
            return;
        }

        // 성공 본문 매핑은 SCRUM-104에서 연결한다. 원래 기한 경과만 조건부로 정리한다.
        expireIfDue(accepted, permit);
    }

    /** 기한 내에는 상류 실패를 저장하고 잠금 대기 중 기한에 도달하면 기존 만료 판정이 우선한다. */
    private void fail(AcceptedTurn permit) {
        results.fail(permit, "AI_UPSTREAM_FAILED", null, null);
    }

    /** 기한을 지난 최초 요청만 기존 정리 진입점으로 전달한다. */
    private boolean expireIfDue(Acceptance accepted, AcceptedTurn permit) {
        if (conversations.currentTime().isBefore(accepted.processingDeadlineAt())) {
            return false;
        }
        results.expireOverdue(permit.accountId(), permit.childId(), permit.conversationId());
        return true;
    }
}
