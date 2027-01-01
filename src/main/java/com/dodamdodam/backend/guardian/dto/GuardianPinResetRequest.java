package com.dodamdodam.backend.guardian.dto;

import com.dodamdodam.backend.auth.application.EmailVerificationService;
import com.dodamdodam.backend.auth.exception.EmailVerificationException;
import tools.jackson.databind.JsonNode;

import java.util.Set;
import java.util.regex.Pattern;

public record GuardianPinResetRequest(String newPin, String verificationToken) {
    private static final Set<String> FIELDS = Set.of("newPin", "verificationToken");
    private static final Pattern PIN = Pattern.compile("[0-9]{4}");

    /** 재설정에는 새 PIN과 이메일 재인증 토큰이 모두 필요하다. */
    public static GuardianPinResetRequest fromJson(JsonNode body) {
        if (body == null || !body.isObject() || !FIELDS.containsAll(body.propertyNames())) {
            throw EmailVerificationException.validation("body");
        }
        var newPin = body.get("newPin");
        if (newPin == null || !newPin.isString() || !PIN.matcher(newPin.stringValue()).matches()) {
            throw EmailVerificationException.validation("newPin");
        }
        var token = body.get("verificationToken");
        if (token == null || !token.isString() || !EmailVerificationService.isTokenFormatValid(token.stringValue())) {
            throw EmailVerificationException.validation("verificationToken");
        }
        return new GuardianPinResetRequest(newPin.stringValue(), token.stringValue());
    }

    /** 진단 문자열에 새 PIN과 인증 토큰이 노출되지 않게 한다. */
    @Override
    public String toString() {
        return "GuardianPinResetRequest[redacted]";
    }
}
