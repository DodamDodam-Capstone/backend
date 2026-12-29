package com.dodamdodam.backend.guardian.api;

import com.dodamdodam.backend.auth.session.AuthStateUnavailableException;
import com.dodamdodam.backend.auth.session.AuthenticatedSessionService;
import com.dodamdodam.backend.auth.session.SessionSecurityRepository;
import com.dodamdodam.backend.global.error.ApiErrorResponses;
import com.dodamdodam.backend.global.web.Part1JsonRequestGuardFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.List;
import org.springframework.core.convert.ConversionException;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class GuardianLockController {
    private final AuthenticatedSessionService authentication;
    private final SessionSecurityRepository sessions;

    /** 로그인 문맥 검증과 보호자 잠금 트랜잭션을 연결한다. */
    public GuardianLockController(AuthenticatedSessionService authentication, SessionSecurityRepository sessions) {
        this.authentication = authentication;
        this.sessions = sessions;
    }

    /** PIN 설정·확인 여부와 관계없이 현재 로그인에서만 보호자 권한을 해제한다. */
    @PostMapping("/api/v1/guardian/lock")
    public ResponseEntity<?> lock(HttpServletRequest request, HttpServletResponse response) {
        var current = authentication.requireAuthenticatedSession(request);
        if (!Boolean.TRUE.equals(request.getAttribute(Part1JsonRequestGuardFilter.EMPTY_BODY))) {
            return ResponseEntity.badRequest().body(ApiErrorResponses.body(
                    response, "VALIDATION_FAILED", "요청 본문은 비어 있어야 합니다.", List.of()));
        }
        try {
            sessions.lockGuardian(current.accountId(), current.securityContextId());
            return ResponseEntity.noContent().build();
        }
        catch (DataAccessException | TransactionException | ConversionException failure) {
            throw new AuthStateUnavailableException(failure);
        }
    }
}
