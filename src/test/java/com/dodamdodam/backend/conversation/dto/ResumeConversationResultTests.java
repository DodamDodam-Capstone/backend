package com.dodamdodam.backend.conversation.dto;

import com.dodamdodam.backend.conversation.domain.TextVisibility;
import com.dodamdodam.backend.conversation.domain.TurnStatus;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ResumeConversationResultTests {

    private static final OffsetDateTime STARTED_AT = OffsetDateTime.parse("2026-10-03T14:58:00.987654Z");
    private static final StartConversationResult START = new StartConversationResult(
            UUID.randomUUID(), "ACTIVE", STARTED_AT, LocalDate.of(2026, 10, 3),
            OffsetDateTime.parse("2026-10-03T15:00:00Z"));
    private static final TurnView SUCCESS = new TurnView(UUID.randomUUID(), 1, TurnStatus.SUCCEEDED,
            "오늘 놀았어", TextVisibility.VISIBLE, "가려진 답변", TextVisibility.REDACTED,
            STARTED_AT.plusSeconds(1), STARTED_AT.plusSeconds(3), null);
    private static final TurnView FAILURE = new TurnView(UUID.randomUUID(), 2, TurnStatus.FAILED,
            null, TextVisibility.OMITTED, null, TextVisibility.OMITTED,
            STARTED_AT.plusSeconds(5), STARTED_AT.plusSeconds(35), "AI_TIMEOUT");

    // 전역 null 생략 설정에서도 이어하기 응답의 필수 키는 남아야 한다.
    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(JacksonAutoConfiguration.class))
            .withPropertyValues("spring.jackson.default-property-inclusion=non_null");

    @Test
    void emptyAndTerminalKeepExplicitNull() {
        var empty = ResumeConversationResult.from(START, List.of());
        var terminal = ResumeConversationResult.from(START, List.of(SUCCESS, FAILURE));

        assertThat(empty.turns()).isEmpty();
        assertThat(terminal.turns()).containsExactly(SUCCESS, FAILURE);
        contextRunner.run(context -> {
            var mapper = context.getBean(JsonMapper.class);
            for (var result : List.of(empty, terminal)) {
                assertThat(result.processingTurnId()).isNull();
                var json = mapper.readTree(mapper.writeValueAsString(result));
                assertThat(json.path("processingTurnId").isNull()).isTrue();
                assertThat(json.path("turns").isArray()).isTrue();
                assertThat(json.path("turns").size()).isEqualTo(result.turns().size());
            }
        });
    }

    @Test
    void processingIdComesFromReturnedTurns() {
        var pending = processing(3);
        var source = new ArrayList<>(List.of(SUCCESS, FAILURE, pending));
        var result = ResumeConversationResult.from(START, source);

        // 호출자가 원본을 변경해도 발화 목록과 처리 중 ID가 어긋나면 안 된다.
        source.clear();
        assertThat(result.turns()).containsExactly(SUCCESS, FAILURE, pending);
        assertThat(result.processingTurnId()).isEqualTo(pending.turnId());
        assertThatThrownBy(() -> result.turns().clear()).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void rejectsMultipleProcessingTurns() {
        var turns = List.of(processing(1), processing(2));
        assertThatThrownBy(() -> ResumeConversationResult.from(START, turns))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void serializesOnlyPublicFieldsAtKstSeconds() {
        var pending = processing(2);
        var result = ResumeConversationResult.from(START, List.of(SUCCESS, pending));

        contextRunner.run(context -> {
            var mapper = context.getBean(JsonMapper.class);
            var actual = mapper.readTree(mapper.writeValueAsString(result));
            var expected = mapper.readTree("""
                    {
                      "conversationId": "%s", "status": "ACTIVE", "startedAt": "2026-10-03T23:58:00+09:00",
                      "turns": [
                        {
                          "turnId": "%s", "sequence": 1, "status": "SUCCEEDED",
                          "childText": "오늘 놀았어", "childTextVisibility": "VISIBLE",
                          "replyText": "가려진 답변", "replyTextVisibility": "REDACTED",
                          "createdAt": "2026-10-03T23:58:01+09:00", "completedAt": "2026-10-03T23:58:03+09:00",
                          "errorCode": null
                        },
                        {
                          "turnId": "%s", "sequence": 2, "status": "PROCESSING",
                          "childText": null, "childTextVisibility": "OMITTED",
                          "replyText": null, "replyTextVisibility": "OMITTED",
                          "createdAt": "2026-10-03T23:58:40+09:00", "completedAt": null, "errorCode": null
                        }
                      ],
                      "processingTurnId": "%s", "serviceDate": "2026-10-03",
                      "scheduledEndAt": "2026-10-04T00:00:00+09:00"
                    }
                    """.formatted(START.conversationId(), SUCCESS.turnId(), pending.turnId(), pending.turnId()));
            assertThat(actual).isEqualTo(expected);
        });
    }

    private static TurnView processing(int sequence) {
        return new TurnView(UUID.randomUUID(), sequence, TurnStatus.PROCESSING,
                null, TextVisibility.OMITTED, null, TextVisibility.OMITTED,
                STARTED_AT.plusSeconds(40), null, null);
    }
}
