package com.dodamdodam.backend.conversation.dto;

import com.dodamdodam.backend.conversation.domain.TurnStatus;
import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

@JsonInclude(JsonInclude.Include.ALWAYS)
public record ResumeConversationResult(
    UUID conversationId,
    String status,

    @JsonFormat(shape = JsonFormat.Shape.STRING,
            pattern = "yyyy-MM-dd'T'HH:mm:ssXXX",
            timezone = "Asia/Seoul")
    OffsetDateTime startedAt,

    List<TurnView> turns,
    UUID processingTurnId,
    LocalDate serviceDate,

    @JsonFormat(shape = JsonFormat.Shape.STRING,
        pattern = "yyyy-MM-dd'T'HH:mm:ssXXX",
        timezone = "Asia/Seoul")
    OffsetDateTime scheduledEndAt
) {

    /** 동일한 발화 목록에서 처리 중인 발화 ID를 추출해 응답을 구성한다. */
    public static ResumeConversationResult from(
            StartConversationResult start,
            List<TurnView> turns) {
        Objects.requireNonNull(start, "start");

        List<TurnView> snapshot = List.copyOf(turns);

        UUID processingTurnId = null;

        for (TurnView turn : snapshot) {
            if (turn.status() != TurnStatus.PROCESSING) {
                continue;
            }

            if (processingTurnId != null) {
                throw new IllegalStateException(
                        "한 대화에 처리 중인 발화가 두 개 이상 존재합니다");
            }

            processingTurnId = Objects.requireNonNull(turn.turnId(), "turnId");
        }

        return new ResumeConversationResult(
            start.conversationId(),
            start.status(),
            start.startedAt(),
            snapshot,
            processingTurnId,
            start.serviceDate(),
            start.scheduledEndAt()
        );
    }
}
