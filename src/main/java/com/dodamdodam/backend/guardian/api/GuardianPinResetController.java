package com.dodamdodam.backend.guardian.api;

import com.dodamdodam.backend.auth.exception.EmailVerificationException;
import com.dodamdodam.backend.auth.session.AuthStateUnavailableException;
import com.dodamdodam.backend.auth.session.AuthenticatedSessionService;
import com.dodamdodam.backend.guardian.application.GuardianPinResetService;
import com.dodamdodam.backend.guardian.dto.GuardianPinResetRequest;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.InsufficientAuthenticationException;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

@RestController
public class GuardianPinResetController {
    private final AuthenticatedSessionService authentication;
    private final GuardianPinResetService service;
    private final JsonMapper mapper;

    /** 세션과 재설정 서비스를 연결하고 중복 키와 추가 JSON을 거부한다. */
    public GuardianPinResetController(AuthenticatedSessionService authentication, GuardianPinResetService service,
                                      JsonMapper mapper) {
        this.authentication = authentication;
        this.service = service;
        this.mapper = mapper.rebuild().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    }

    /** 인증한 세션의 ID를 재검증에 전달하고 재설정 성공 시 본문 없는 204를 반환한다. */
    @PostMapping("/api/v1/guardian/pin/reset")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void reset(HttpServletRequest request) throws IOException {
        var current = authentication.requireAuthenticatedSession(request);
        var session = request.getSession(false);
        if (session == null) {
            throw new InsufficientAuthenticationException("로그인이 필요합니다.");
        }
        try {
            var bytes = ByteBuffer.wrap(request.getInputStream().readAllBytes());
            var json = StandardCharsets.UTF_8.newDecoder().decode(bytes).toString();
            var input = GuardianPinResetRequest.fromJson(mapper.readTree(json));
            service.reset(current, input, session.getId());
        }
        catch (JacksonException | CharacterCodingException invalid) {
            throw EmailVerificationException.validation("body");
        }
        catch (DataAccessException | TransactionException unavailable) {
            throw new AuthStateUnavailableException(unavailable);
        }
    }
}
