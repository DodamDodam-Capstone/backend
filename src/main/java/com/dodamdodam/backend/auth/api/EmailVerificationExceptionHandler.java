package com.dodamdodam.backend.auth.api;

import com.dodamdodam.backend.auth.exception.*;
import com.dodamdodam.backend.global.error.*;
import com.dodamdodam.backend.guardian.api.GuardianPinResetController;
import com.dodamdodam.backend.guardian.api.GuardianPinSetupController;
import com.dodamdodam.backend.guardian.api.GuardianUnlockController;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@Order(Ordered.HIGHEST_PRECEDENCE)
@RestControllerAdvice(assignableTypes = {
        EmailVerificationController.class, SignupController.class,
        GuardianPinSetupController.class, GuardianPinResetController.class, GuardianUnlockController.class
})
public class EmailVerificationExceptionHandler {
    /** 이메일 증명과 증명 사용 경로의 오류를 고정 코드와 필드 목록으로 반환한다. */
    @ExceptionHandler(EmailVerificationException.class)
    public ResponseEntity<ApiErrorResponse> handle(EmailVerificationException failure, HttpServletResponse response) {
        return ResponseEntity.status(failure.status()).body(ApiErrorResponses.body(response,
                failure.code(), failure.getMessage(), failure.fields()));
    }

    /** 적용 제한 중 가장 늦은 재시도까지 계산된 초를 헤더에도 표시한다. */
    @ExceptionHandler(AuthRateLimitException.class)
    public ResponseEntity<ApiErrorResponse> limited(AuthRateLimitException failure, HttpServletResponse response) {
        response.setHeader("Retry-After", Long.toString(failure.retryAfterSeconds()));
        return ResponseEntity.status(429).body(ApiErrorResponses.body(response, failure.code(), failure.getMessage(), java.util.List.of()));
    }

}
