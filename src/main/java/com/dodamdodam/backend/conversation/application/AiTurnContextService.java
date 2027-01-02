package com.dodamdodam.backend.conversation.application;

import com.dodamdodam.backend.child.exception.ChildException;
import com.dodamdodam.backend.child.infrastructure.ChildRepository;
import com.dodamdodam.backend.conversation.dto.AiTurnMetadata;
import com.dodamdodam.backend.conversation.infrastructure.ConversationRepository;
import com.dodamdodam.backend.conversation.infrastructure.ConversationTurnRepository;
import java.time.format.DateTimeFormatter;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class AiTurnContextService {

    private final ChildRepository children;
    private final ConversationRepository conversations;
    private final ConversationTurnRepository turns;
    private final TransactionTemplate snapshot;

    /** 여러 SELECT가 같은 PostgreSQL 스냅샷을 사용하도록 조회 경계를 설정한다. */
    public AiTurnContextService(ChildRepository children, ConversationRepository conversations,
                                ConversationTurnRepository turns, PlatformTransactionManager transactions) {
        this.children = children;
        this.conversations = conversations;
        this.turns = turns;
        this.snapshot = new TransactionTemplate(transactions);
        this.snapshot.setReadOnly(true);
        this.snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }

    /** 최초 접수 커밋 이후 호출하며, 문맥을 완전히 읽고 트랜잭션을 닫은 뒤 반환한다. */
    @Transactional(propagation = Propagation.NEVER)
    public AiTurnMetadata read(TurnAcceptanceService.Acceptance acceptance) {
        var permit = acceptance.completionPermit().orElseThrow(
                () -> new IllegalArgumentException("신규 발화의 접수 자격이 필요합니다."));
        // 최초 SELECT 전에 커밋된 변경을 모두 반영하고 이후에는 섞이지 않도록 한다.
        return Objects.requireNonNull(snapshot.execute(_ -> {
            var child = children.findOwned(permit.accountId(), permit.childId()).orElseThrow(ChildException::notFound);
            var summaries = conversations.listPreviousReadySummaries(permit.childId(), permit.conversationId());
            var history = turns.listAiHistory(permit.conversationId(), acceptance.turn().sequence());
            var document = children.findPersonalizationDocument(permit.childId()).orElseThrow(ChildException::notFound);
            return new AiTurnMetadata(UUID.randomUUID(), permit.conversationId(), permit.turnId(), "ko-KR",
                    DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(acceptance.processingDeadlineAt()),
                    new AiTurnMetadata.Child(child.nickname(), child.interests()),
                    summaries, history, document.personalizationDocument());
        }));
    }
}
