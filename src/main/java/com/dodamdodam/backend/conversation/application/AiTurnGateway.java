package com.dodamdodam.backend.conversation.application;

import com.dodamdodam.backend.conversation.dto.AiTurnRequest;
import org.springframework.http.ResponseEntity;

/** P0 Mock과 후속 AI 서버 연결의 공통 발화 요청 경계다. */
public interface AiTurnGateway {

    /** 문맥 트랜잭션 종료 후 호출하며 내부 HTTP 상태와 JSON 또는 multipart 본문을 그대로 돌려준다. */
    ResponseEntity<byte[]> request(AiTurnRequest request);
}
