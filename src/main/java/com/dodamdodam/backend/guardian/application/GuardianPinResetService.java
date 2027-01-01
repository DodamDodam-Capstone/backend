package com.dodamdodam.backend.guardian.application;

import com.dodamdodam.backend.auth.application.EmailVerificationService;
import com.dodamdodam.backend.auth.dto.IssueEmailVerificationRequest.Purpose;
import com.dodamdodam.backend.auth.exception.EmailVerificationException;
import com.dodamdodam.backend.auth.infrastructure.EmailVerificationAccountRepository;
import com.dodamdodam.backend.auth.infrastructure.EmailVerificationRepository;
import com.dodamdodam.backend.auth.session.AuthStateUnavailableException;
import com.dodamdodam.backend.auth.session.AuthenticatedSession;
import com.dodamdodam.backend.auth.session.AuthenticatedSessionService;
import com.dodamdodam.backend.auth.session.SessionSecurityRepository;
import com.dodamdodam.backend.guardian.dto.GuardianPinResetRequest;
import com.dodamdodam.backend.guardian.infrastructure.GuardianAccessRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class GuardianPinResetService {
    private final SessionSecurityRepository sessions;
    private final AuthenticatedSessionService authentication;
    private final EmailVerificationAccountRepository accounts;
    private final EmailVerificationService verification;
    private final EmailVerificationRepository proofs;
    private final GuardianAccessRepository guardian;
    private final GuardianPinHasher pins;

    /** 저장 세션과 인증 문맥 확인, 이메일 증명, PIN 저장에 필요한 의존성을 연결한다. */
    public GuardianPinResetService(SessionSecurityRepository sessions, AuthenticatedSessionService authentication,
                                   EmailVerificationAccountRepository accounts,
                                   EmailVerificationService verification, EmailVerificationRepository proofs,
                                   GuardianAccessRepository guardian, GuardianPinHasher pins) {
        this.sessions = sessions;
        this.authentication = authentication;
        this.accounts = accounts;
        this.verification = verification;
        this.proofs = proofs;
        this.guardian = guardian;
        this.pins = pins;
    }

    /** 마지막 쓰기 후에도 세션이 유효할 때만 토큰 소비, PIN 교체, 다른 PIN 증명 폐기를 함께 커밋한다. */
    @Transactional
    public void reset(AuthenticatedSession current, GuardianPinResetRequest input, String sessionId) {
        var accountId = current.accountId();
        sessions.requireCurrentContextForUpdate(accountId, current.securityContextId());
        if (!accounts.lockPin(accountId)) {
            throw EmailVerificationException.pinNotSet();
        }

        verification.consume(input.verificationToken(), Purpose.PIN_RESET, current);
        String hash;
        try {
            hash = pins.encode(input.newPin());
        }
        catch (RuntimeException unavailable) {
            // 인코더 예외에 포함될 수 있는 PIN이나 해시를 전달하지 않는다.
            throw new AuthStateUnavailableException();
        }

        // 잠금 대기나 해시 계산 중 Spring 세션만 사라져도 토큰 소비까지 롤백해야 한다.
        sessions.requireCurrentContextAfterLock(accountId, current.securityContextId());
        authentication.requireCurrentStoredSession(sessionId, current);
        guardian.replacePin(accountId, hash);
        proofs.invalidateAccountPinProofs(accountId);

        // PIN 교체와 증명 폐기도 잠금을 기다릴 수 있어 커밋 전에 세션을 다시 확인한다.
        authentication.requireCurrentStoredSession(sessionId, current);
    }
}
