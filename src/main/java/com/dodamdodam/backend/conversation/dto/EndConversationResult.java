package com.dodamdodam.backend.conversation.dto;

import com.dodamdodam.backend.conversation.domain.ConversationStatus;
import com.dodamdodam.backend.conversation.domain.SummaryStatus;
import com.dodamdodam.backend.conversation.infrastructure.ConversationClosureRepository.ClosureState;
import com.fasterxml.jackson.annotation.JsonFormat;
import java.time.OffsetDateTime;
import java.util.UUID;

/** 대화 종료 대기와 종료 완료 응답의 공통 반환 타입이다. */
public sealed interface EndConversationResult {
    /** 기존 처리 중 발화가 남아 있는 종료 대기 응답이다. */
    record EndPendingReceipt(
        UUID conversationId,
        ConversationStatus status
    ) implements EndConversationResult { }

    /** 실제 종료 시각과 요약 상태만 포함하는 종료 완료 응답이다. */
    record EndReceipt(
        UUID conversationId,
        ConversationStatus status,

        @JsonFormat(
            shape = JsonFormat.Shape.STRING,
            pattern = "yyyy-MM-dd'T'HH:mm:ssXXX",
            timezone = "Asia/Seoul"
        )
        OffsetDateTime endedAt,

        SummaryStatus summaryStatus
    ) implements EndConversationResult { }

    /** 내부 종료 상태를 공개 가능한 종료 대기 또는 완료 응답으로 변환한다. */
    static EndConversationResult from(ClosureState state) {
        if ("CLOSING".equals(state.status())) {
            return new EndPendingReceipt(
                state.conversationId(),
                ConversationStatus.CLOSING
            );
        }

        if (!"ENDED".equals(state.status())) {
            throw new IllegalStateException(
                "종료 대기 또는 종료 완료 상태만 응답할 수 있습니다."
            );
        }

        if (state.endedAt() == null) {
            throw new IllegalStateException(
                "종료 완료 시각이 존재하지 않습니다."
            );
        }

        var summaryStatus = switch (state.summaryStatus()) {
            case "PENDING", "READY", "FAILED", "EMPTY" ->
                SummaryStatus.valueOf(state.summaryStatus());

            case null, default -> throw new IllegalStateException(
                "종료 완료 응답에 사용할 수 없는 요약 상태입니다."
            );
        };

        return new EndReceipt(
            state.conversationId(),
            ConversationStatus.ENDED,
            state.endedAt(),
            summaryStatus
        );
    }
}
