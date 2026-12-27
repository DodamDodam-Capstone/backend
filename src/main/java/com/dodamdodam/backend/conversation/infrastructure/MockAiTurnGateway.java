package com.dodamdodam.backend.conversation.infrastructure;

import com.dodamdodam.backend.conversation.application.AiTurnGateway;
import com.dodamdodam.backend.conversation.dto.AiTurnRequest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;

/** P0에서 네트워크 없이 BE–AI 응답 계약을 재현한다. */
@Component
public class MockAiTurnGateway implements AiTurnGateway {

    private final Outcome outcome;
    private final Duration delay;

    /** P0 기본 호출은 성공하며 음성 출력은 제공하지 않는다. */
    public MockAiTurnGateway() {
        this(Outcome.SUCCESS, Duration.ZERO);
    }

    /** 계약 테스트에서 응답 유형과 지연 시간을 명시적으로 정한다. */
    MockAiTurnGateway(Outcome outcome, Duration delay) {
        this.outcome = outcome;
        this.delay = delay;
    }

    /** 실제 계수 없이 AI 서버의 초과 응답을 재현하고 공개 오류로 변환하지 않는다. */
    @Override
    public ResponseEntity<byte[]> request(AiTurnRequest request) {
        if (!delay.isZero()) {
            try {
                Thread.sleep(delay);
            }
            catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("AI Mock 요청이 중단되었습니다.", failure);
            }
        }
        return switch (outcome) {
            case SUCCESS -> success(request);
            case CONTEXT_TOO_LARGE -> json(HttpStatus.CONTENT_TOO_LARGE, """
                    {"error":{"stage":"REQUEST","code":"CONTEXT_TOO_LARGE"}}
                    """);
            case UNAVAILABLE -> throw new IllegalStateException("AI Mock 연결에 실패했습니다.");
        };
    }

    /** 요청의 세 식별자와 허용된 고정 테스트 문구로 무음 성공을 구성한다. */
    private ResponseEntity<byte[]> success(AiTurnRequest request) {
        var metadata = request.metadata();
        return json(HttpStatus.OK, """
                {
                  "requestId":"%s",
                  "conversationId":"%s",
                  "turnId":"%s",
                  "status":"SUCCEEDED",
                  "stt":{"text":"안녕!","visibility":"VISIBLE","saveAllowed":true,"displayAllowed":true},
                  "reply":{"text":"반가워!","visibility":"VISIBLE","saveAllowed":true,"displayAllowed":true},
                  "tts":{"contentType":null,"allowed":false},
                  "error":null
                }
                """.formatted(metadata.requestId(), metadata.conversationId(), metadata.turnId()));
    }

    /** 내부 HTTP 응답의 상태와 JSON 콘텐츠 타입을 함께 반환한다. */
    private ResponseEntity<byte[]> json(HttpStatus status, String body) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON)
                .body(body.getBytes(StandardCharsets.UTF_8));
    }

    enum Outcome { SUCCESS, CONTEXT_TOO_LARGE, UNAVAILABLE }
}
