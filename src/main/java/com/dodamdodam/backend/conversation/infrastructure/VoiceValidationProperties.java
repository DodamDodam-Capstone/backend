package com.dodamdodam.backend.conversation.infrastructure;

import java.nio.file.Path;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** 음성 검증 프로세스의 실행 경로와 자원 한도다. */
@ConfigurationProperties("app.conversation.voice-validation")
public record VoiceValidationProperties(String ffmpeg, String ffprobe, Path tempDirectory,
                                        Duration timeout, int maxConcurrent) {

    /** 무제한 실행이나 잘못된 실행 경로를 기동 시 거부한다. */
    public VoiceValidationProperties {
        if (ffmpeg == null || ffmpeg.isBlank() || ffprobe == null || ffprobe.isBlank() || tempDirectory == null) {
            throw new IllegalArgumentException("음성 검증 실행 경로와 임시 디렉터리가 필요합니다.");
        }
        if (timeout == null || timeout.isZero() || timeout.isNegative()
                || timeout.compareTo(Duration.ofMinutes(1)) > 0 || maxConcurrent < 1 || maxConcurrent > 32) {
            throw new IllegalArgumentException("음성 검증 제한은 0초 초과 60초 이하, 동시 1~32개여야 합니다.");
        }
    }
}
