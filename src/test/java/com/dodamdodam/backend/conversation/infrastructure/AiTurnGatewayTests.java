package com.dodamdodam.backend.conversation.infrastructure;

import com.dodamdodam.backend.conversation.dto.AiTurnMetadata;
import com.dodamdodam.backend.conversation.dto.AiTurnRequest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class AiTurnGatewayTests {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final UUID REQUEST_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final UUID CONVERSATION_ID = UUID.fromString("00000000-0000-0000-0000-000000000002");
    private static final UUID TURN_ID = UUID.fromString("00000000-0000-0000-0000-000000000003");
    private static final byte[] AUDIO = {0x1a, 0x45, (byte) 0xdf, (byte) 0xa3, 0x0d, 0x0a, 0};

    @Test
    void encodesExactlyTwoPartsWithOriginalAudioBytesAndContractMetadata() {
        var turn = new AiTurnMetadata.PreviousTurn(2, null, "허용 답변");
        var original = AUDIO.clone();
        var request = new AiTurnRequest(original, metadata(List.of(turn), null));
        original[0] = 0;
        var client = RestClient.builder().baseUrl("http://ai.test");
        var server = MockRestServiceServer.bindTo(client).build();
        server.expect(requestTo("http://ai.test/internal/ai/turns"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(outgoing -> {
                    var contentType = outgoing.getHeaders().getContentType();
                    assertThat(contentType).isNotNull();
                    assertThat(contentType.isCompatibleWith(MediaType.MULTIPART_FORM_DATA)).isTrue();
                    var boundary = "--" + contentType.getParameter("boundary");
                    var bytes = ((MockClientHttpRequest) outgoing).getBodyAsBytes();
                    var parts = new String(bytes, StandardCharsets.ISO_8859_1).split(Pattern.quote(boundary), -1);
                    assertThat(parts).hasSize(4);

                    var audio = parts[1].split("\r\n\r\n", 2);
                    assertThat(audio[0]).contains("name=\"audio\"").contains("Content-Type: audio/webm");
                    assertThat(audio[1]).endsWith("\r\n");
                    assertThat(audio[1].substring(0, audio[1].length() - 2).getBytes(StandardCharsets.ISO_8859_1))
                            .containsExactly(AUDIO);

                    var metadata = parts[2].split("\r\n\r\n", 2);
                    assertThat(metadata[0]).contains("name=\"metadata\"").contains("Content-Type: application/json");
                    assertThat(JSON.readTree(metadata[1].getBytes(StandardCharsets.ISO_8859_1))).isEqualTo(JSON.readTree("""
                            {
                              "requestId":"00000000-0000-0000-0000-000000000001",
                              "conversationId":"00000000-0000-0000-0000-000000000002",
                              "turnId":"00000000-0000-0000-0000-000000000003",
                              "locale":"ko-KR",
                              "deadline":"2026-10-03T14:00:20.123456+09:00",
                              "child":{"nickname":"별이","interests":[]},
                              "previousSummaries":[],
                              "previousTurns":[{"sequence":2,"childText":null,"replyText":"허용 답변"}],
                              "personalizationDocument":null
                            }
                            """));
                })
                .andRespond(withSuccess());

        client.build().post().uri(AiTurnRequest.PATH).contentType(MediaType.MULTIPART_FORM_DATA)
                .body(request.multipartBody()).retrieve().toBodilessEntity();

        server.verify();
    }

    @Test
    void mockReturnsJsonSuccessWithoutAudioAndEchoesOnlyContractIdentifiers() {
        var request = new AiTurnRequest(AUDIO, metadata(List.of(), "개인화 문서"));
        var result = new MockAiTurnGateway().request(request);

        assertThat(result.getStatusCode().value()).isEqualTo(200);
        assertThat(result.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_JSON);
        assertThat(JSON.readTree(result.getBody())).isEqualTo(JSON.readTree("""
                {
                  "requestId":"00000000-0000-0000-0000-000000000001",
                  "conversationId":"00000000-0000-0000-0000-000000000002",
                  "turnId":"00000000-0000-0000-0000-000000000003",
                  "status":"SUCCEEDED",
                  "stt":{"text":"안녕!","visibility":"VISIBLE","saveAllowed":true,"displayAllowed":true},
                  "reply":{"text":"반가워!","visibility":"VISIBLE","saveAllowed":true,"displayAllowed":true},
                  "tts":{"allowed":false,"contentType":null},
                  "error":null
                }
                """));
    }

    @Test
    void mockSimulatesAiTokenRejectionWithoutComputingTokens() {
        var request = new AiTurnRequest(AUDIO, metadata(List.of(), null));
        var gateway = new MockAiTurnGateway(MockAiTurnGateway.Outcome.CONTEXT_TOO_LARGE, Duration.ZERO);

        var result = gateway.request(request);

        assertThat(result.getStatusCode().value()).isEqualTo(413);
        assertThat(result.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_JSON);
        assertThat(JSON.readTree(result.getBody())).isEqualTo(JSON.readTree("""
                {"error":{"stage":"REQUEST","code":"CONTEXT_TOO_LARGE"}}
                """));
    }

    @Test
    void mockCanFailOrBeInterruptedDuringDelay() {
        var request = new AiTurnRequest(AUDIO, metadata(List.of(), null));
        var unavailable = new MockAiTurnGateway(MockAiTurnGateway.Outcome.UNAVAILABLE, Duration.ZERO);
        var delayed = new MockAiTurnGateway(MockAiTurnGateway.Outcome.SUCCESS, Duration.ofSeconds(1));

        assertThatThrownBy(() -> unavailable.request(request)).isInstanceOf(IllegalStateException.class);
        Thread.currentThread().interrupt();
        try {
            assertThatThrownBy(() -> delayed.request(request)).hasCauseInstanceOf(InterruptedException.class);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        }
        finally {
            Thread.interrupted();
        }
    }

    @Test
    void hidesContextInDiagnosticStrings() {
        var history = new AiTurnMetadata.PreviousTurn(1, "허용 발화", "허용 답변");
        var summary = new AiTurnMetadata.PreviousSummary("주제", "요약");
        var metadata = metadata(List.of(history), "개인화 문서");

        assertThat(metadata.toString()).doesNotContain("개인화 문서", "별이", REQUEST_ID.toString());
        assertThat(metadata.child().toString()).doesNotContain("별이");
        assertThat(history.toString()).doesNotContain("허용 발화", "허용 답변");
        assertThat(summary.toString()).doesNotContain("주제", "요약");
        assertThat(new AiTurnRequest(AUDIO, metadata).multipartBody().toString())
                .doesNotContain("개인화 문서", "별이", "허용 발화", "허용 답변", REQUEST_ID.toString());
    }

    private AiTurnMetadata metadata(List<AiTurnMetadata.PreviousTurn> turns, String document) {
        return new AiTurnMetadata(REQUEST_ID, CONVERSATION_ID, TURN_ID, "ko-KR", "2026-10-03T14:00:20.123456+09:00",
                new AiTurnMetadata.Child("별이", List.of()), List.of(), turns, document);
    }
}
