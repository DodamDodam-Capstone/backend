package com.dodamdodam.backend.guardian.dto;

import com.dodamdodam.backend.auth.exception.EmailVerificationException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class GuardianPinResetRequestTests {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String TOKEN = "00000000-0000-4000-8000-000000000000." + "A".repeat(43);

    @ParameterizedTest
    @ValueSource(strings = {"0012", "0000"})
    void preservesLeadingZerosAndRedactsBothFields(String pin) {
        var body = JSON.createObjectNode().put("newPin", pin).put("verificationToken", TOKEN);
        var request = GuardianPinResetRequest.fromJson(body);

        assertThat(request.newPin()).isEqualTo(pin);
        assertThat(request.verificationToken()).isEqualTo(TOKEN);
        assertThat(request.toString()).doesNotContain(pin, TOKEN);
    }

    @Test
    void rejectsNonObjectsAndExtraFields() {
        rejects(null, "body");
        rejects(JSON.createArrayNode(), "body");
        rejects(JSON.createObjectNode().put("newPin", "0012").put("verificationToken", TOKEN)
                .put("accountId", "untrusted"), "body");
    }

    @ParameterizedTest
    @ValueSource(strings = {"123", "01234", "１２３４", "12a4", "1234\n"})
    void requiresExactlyFourAsciiDigits(String pin) {
        rejects(JSON.createObjectNode().put("newPin", pin).put("verificationToken", TOKEN), "newPin");
    }

    @Test
    void requiresPinWithoutNumericCoercion() {
        var body = JSON.createObjectNode().put("verificationToken", TOKEN);
        rejects(body, "newPin");
        rejects(body.putNull("newPin"), "newPin");
        rejects(body.put("newPin", 1234), "newPin");
    }

    @Test
    void requiresWellFormedToken() {
        // 최초 설정과 달리 재설정에서는 토큰이 누락돼도 입력 오류다.
        var body = JSON.createObjectNode().put("newPin", "0012");
        rejects(body, "verificationToken");
        rejects(body.putNull("verificationToken"), "verificationToken");
        rejects(body.put("verificationToken", 123), "verificationToken");
        rejects(body.put("verificationToken", TOKEN + " "), "verificationToken");
    }

    private static void rejects(JsonNode body, String field) {
        var failure = assertThrows(EmailVerificationException.class, () -> GuardianPinResetRequest.fromJson(body));
        assertThat(failure.status()).isEqualTo(400);
        assertThat(failure.code()).isEqualTo("VALIDATION_FAILED");
        assertThat(failure.fields()).extracting(error -> error.field()).containsExactly(field);
    }
}
