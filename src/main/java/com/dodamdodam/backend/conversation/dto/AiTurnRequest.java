package com.dodamdodam.backend.conversation.dto;

import java.util.Objects;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;

/** 검증을 통과한 원본 WebM과 문맥을 내부 발화 요청으로 묶는다. */
public final class AiTurnRequest {

    public static final String PATH = "/internal/ai/turns";
    private static final MediaType WEBM_AUDIO = MediaType.parseMediaType("audio/webm");

    private final byte[] audio;
    private final AiTurnMetadata metadata;

    /** 원본 바이트를 요청 수명 동안 변경할 수 없도록 복사한다. */
    public AiTurnRequest(byte[] audio, AiTurnMetadata metadata) {
        this.audio = Objects.requireNonNull(audio).clone();
        this.metadata = Objects.requireNonNull(metadata);
    }

    /** Mock과 실제 구현이 공통으로 사용하는 요청 식별자와 문맥이다. */
    public AiTurnMetadata metadata() {
        return metadata;
    }

    /** POST 본문에 원본 바이너리와 JSON을 계약의 두 파트로 제공한다. */
    public MultiValueMap<String, HttpEntity<?>> multipartBody() {
        var audioHeaders = new HttpHeaders();
        audioHeaders.setContentType(WEBM_AUDIO);
        audioHeaders.setContentDisposition(ContentDisposition.formData().name("audio").filename("audio.webm").build());
        var metadataHeaders = new HttpHeaders();
        metadataHeaders.setContentType(MediaType.APPLICATION_JSON);
        var parts = new LinkedMultiValueMap<String, HttpEntity<?>>(2);
        parts.add("audio", new HttpEntity<>(new ByteArrayResource(audio.clone()), audioHeaders));
        parts.add("metadata", new HttpEntity<>(metadata, metadataHeaders));
        return parts;
    }
}
