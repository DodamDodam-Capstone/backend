package com.dodamdodam.backend.conversation.api;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockPart;

import static org.assertj.core.api.Assertions.assertThat;

class VoiceMultipartBodyTests {

    @Test
    void splitsPreambleAndPartHeadersAtEveryByteWithoutChangingPayload() {
        var preamble = "see --abc in this line\r\nnote --abc--\r\n";
        var marker = "--abc";
        var audio = "bytes\r\nContent-Length: 99999999\r\nContent-Type: multipart/mixed\r\nkeep";
        var keyHeaders = "Content-Disposition: form-data; name=\"clientRequestId\"\r\n"
                + "Content-Length-Note: keep\r\n Content-Type: multipart/mixed\r\nContent-Length: 99999999\r\n";
        var audioHeaders = "cOnTeNt-LeNgTh: 99999999\r\nContent-Disposition: form-data; name=\"audio\"; "
                + "filename=\"Content-Length.webm\"\r\nContent-Type: audio/webm\r\n";
        var message = marker + " \t\r\n" + keyHeaders + "\r\nkey\r\n" + marker + "\r\n" + audioHeaders
                + "\r\n" + audio + "\r\n" + marker + "--\r\n";
        var input = (preamble + message).getBytes(StandardCharsets.US_ASCII);

        // 실제 HTTP 청크는 컨테이너가 합쳐 읽을 수 있어 버퍼 경계도 직접 고정한다.
        for (int cut = 1; cut < input.length; cut++) {
            var body = new VoiceMultipartBody("abc", 512);
            var output = new ByteArrayOutputStream();
            for (var chunk : List.of(ByteBuffer.wrap(input, 0, cut), ByteBuffer.wrap(input, cut, input.length - cut))) {
                var normalized = body.normalize(chunk.asReadOnlyBuffer(), chunk.limit());
                var bytes = new byte[normalized.remaining()];
                normalized.get(bytes);
                output.writeBytes(bytes);
            }
            var result = output.toString(StandardCharsets.US_ASCII);
            assertThat(result).as("cut=%s", cut).startsWith(marker + "\r\nContent-Disposition")
                    .contains("Content-Length-Note: keep\r\n Content-Type: multipart/mixed", "filename=\"Content-Length.webm\"")
                    .endsWith("\r\n\r\n" + audio + "\r\n" + marker + "--\r\n");
            assertThat(result.substring(0, result.indexOf(audio))).doesNotContainIgnoringCase("Content-Length:");
            assertThat(body.matches(List.of(new MockPart("key", new byte[3]), new MockPart("audio", new byte[audio.length()]))))
                    .isTrue();
        }
    }
}
