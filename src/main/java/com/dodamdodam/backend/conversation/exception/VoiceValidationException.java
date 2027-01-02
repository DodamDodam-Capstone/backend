package com.dodamdodam.backend.conversation.exception;

/** 공개 오류에 매핑하기 전의 내부 음성 검증 실패다. */
public final class VoiceValidationException extends RuntimeException {

    public enum Reason {
        TOO_LARGE, TOO_LONG, INVALID_AUDIO, INPUT_READ_FAILED, TEMP_STORAGE_FAILED,
        PROCESS_UNAVAILABLE, PROCESS_TIMEOUT, PROCESS_OUTPUT_LIMIT, PROCESS_INTERRUPTED, PROCESS_BUSY
    }

    private final Reason reason;

    /** 외부 프로세스의 메시지·파일 경로 없이 정해진 실패 분류만 보존한다. */
    public VoiceValidationException(Reason reason) {
        super("음성 검증 실패: " + reason);
        this.reason = reason;
    }

    /** 업로드 입력과 실행 환경의 오류를 구분한다. */
    public Reason reason() {
        return reason;
    }
}
