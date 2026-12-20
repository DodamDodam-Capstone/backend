package com.dodamdodam.backend.conversation.dto;

import com.dodamdodam.backend.conversation.infrastructure.ConversationClosureRepository.ClosureState;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class EndConversationResultTests {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final UUID ID = UUID.fromString("33333333-3333-4333-8333-333333333333");
    private static final OffsetDateTime SCHEDULED_END = OffsetDateTime.parse("2026-10-03T15:00:00Z");
    private static final OffsetDateTime REQUESTED_AT = OffsetDateTime.parse("2026-10-03T00:00:01Z");
    private static final OffsetDateTime ENDED_AT = OffsetDateTime.parse("2026-10-03T00:00:03.123456Z");

    @Test
    void serializesPendingWithoutContent() {
        var state = new ClosureState(ID, "CLOSING", SCHEDULED_END, REQUESTED_AT, "MANUAL", null, "NOT_STARTED");
        var result = EndConversationResult.from(state);

        // 종료 대기 중에는 완료 전용 필드가 null로도 노출되면 안 된다.
        var actual = JSON.readTree(JSON.writeValueAsString(Map.of("data", result)));
        var expected = JSON.readTree("""
                {
                  "data": {
                    "conversationId": "33333333-3333-4333-8333-333333333333",
                    "status": "CLOSING"
                  }
                }
                """);
        assertThat(actual).isEqualTo(expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {"PENDING", "READY", "FAILED", "EMPTY"})
    void serializesFinalAtKstSeconds(String summaryStatus) {
        var state = new ClosureState(ID, "ENDED", SCHEDULED_END, REQUESTED_AT, "MANUAL", ENDED_AT, summaryStatus);
        var result = EndConversationResult.from(state);

        // 종료 요청 시각과 실제 종료 시각을 구분하고 요약 상태가 바뀌어도 동일한 공개 필드만 허용한다.
        var actual = JSON.readTree(JSON.writeValueAsString(Map.of("data", result)));
        var expected = JSON.readTree("""
                {
                  "data": {
                    "conversationId": "33333333-3333-4333-8333-333333333333",
                    "status": "ENDED",
                    "endedAt": "2026-10-03T09:00:03+09:00",
                    "summaryStatus": "%s"
                  }
                }
                """.formatted(summaryStatus));
        assertThat(actual).isEqualTo(expected);
    }

    @ParameterizedTest
    @MethodSource("invalidStates")
    void rejectsInvalidState(ClosureState state) {
        assertThatThrownBy(() -> EndConversationResult.from(state))
                .isInstanceOf(IllegalStateException.class);
    }

    private static Stream<ClosureState> invalidStates() {
        return Stream.of(
                new ClosureState(ID, "ACTIVE", SCHEDULED_END, null, null, null, "NOT_STARTED"),
                new ClosureState(ID, "ENDED", SCHEDULED_END, REQUESTED_AT, "MANUAL", null, "EMPTY"),
                new ClosureState(ID, "ENDED", SCHEDULED_END, REQUESTED_AT, "MANUAL", ENDED_AT, "NOT_STARTED")
        );
    }
}
