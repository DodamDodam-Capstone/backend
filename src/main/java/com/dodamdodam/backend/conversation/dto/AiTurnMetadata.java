package com.dodamdodam.backend.conversation.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;
import java.util.UUID;

/** BE–AI 발화 요청의 JSON 파트이며 최초 접수 자격과 로그인 정보는 보관하지 않는다. */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record AiTurnMetadata(UUID requestId, UUID conversationId, UUID turnId, String locale, String deadline,
                             Child child, List<PreviousSummary> previousSummaries, List<PreviousTurn> previousTurns,
                             String personalizationDocument) {

    /** DB 트랜잭션 안에서 조립한 문맥 목록을 고정한다. */
    public AiTurnMetadata {
        previousSummaries = List.copyOf(previousSummaries);
        previousTurns = List.copyOf(previousTurns);
    }

    /** 문맥 본문과 식별자를 진단 문자열에서 숨긴다. */
    @Override
    public String toString() {
        return "AiTurnMetadata[redacted]";
    }

    /** 내부 요청에 허용된 자녀 프로필 필드다. */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Child(String nickname, List<String> interests) {

        /** 관심사 목록을 조회 시점의 값으로 고정한다. */
        public Child {
            interests = List.copyOf(interests);
        }

        /** 닉네임과 관심사를 진단 문자열에서 숨긴다. */
        @Override
        public String toString() {
            return "Child[redacted]";
        }
    }

    /** 이전 세션의 허용 요약이며 보호자 조회용 제목과 식별자는 포함하지 않는다. */
    public record PreviousSummary(String topic, String summary) {

        /** 요약의 주제와 본문을 진단 문자열에서 숨긴다. */
        @Override
        public String toString() {
            return "PreviousSummary[redacted]";
        }
    }

    /** 허용되지 않은 쪽은 계약에 따라 명시적 null을 전송한다. */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record PreviousTurn(int sequence, String childText, String replyText) {

        /** 발화와 답변 본문을 진단 문자열에서 숨긴다. */
        @Override
        public String toString() {
            return "PreviousTurn[redacted]";
        }
    }
}
