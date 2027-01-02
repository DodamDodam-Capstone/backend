package com.dodamdodam.backend.conversation.infrastructure;

import com.dodamdodam.backend.conversation.exception.VoiceValidationException;
import java.util.concurrent.Semaphore;
import org.springframework.stereotype.Component;

/** multipart 원본을 보관하는 HTTP 요청 수를 디코더 프로세스와 별도로 제한한다. */
@Component
public class VoiceUploadAdmission {

    private final Semaphore slots;

    /** 같은 설정값을 사용하되 디코더와 독립된 슬롯을 생성한다. */
    public VoiceUploadAdmission(VoiceValidationProperties properties) {
        this.slots = new Semaphore(properties.maxConcurrent());
    }

    /** 파트를 읽기 전에 슬롯을 얻는다. 자리가 없으면 원본을 보관하지 않는다. */
    public void acquire() {
        if (!slots.tryAcquire()) {
            throw new VoiceValidationException(VoiceValidationException.Reason.PROCESS_BUSY);
        }
    }

    /** 원본 사용과 서블릿 파트 정리가 끝난 요청이 확보한 슬롯만 반환한다. */
    public void release() {
        slots.release();
    }
}
