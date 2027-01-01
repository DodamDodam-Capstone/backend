package com.dodamdodam.backend.conversation.infrastructure;

import static com.dodamdodam.backend.conversation.exception.VoiceValidationException.Reason.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.dodamdodam.backend.conversation.exception.VoiceValidationException;
import com.dodamdodam.backend.conversation.infrastructure.VoiceDecoderCleanupFixture.DecodeOutcome;
import java.io.ByteArrayInputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

class VoiceAudioValidatorIntegrationTests {

    private static final String FFMPEG = System.getenv().getOrDefault("VOICE_FFMPEG", "ffmpeg");
    private static final String FFPROBE = System.getenv().getOrDefault("VOICE_FFPROBE", "ffprobe");
    @TempDir Path fixtures;
    @TempDir Path scratch;
    private VoiceAudioValidator validator;

    @BeforeEach
    void configureValidator() {
        validator = new VoiceAudioValidator(new VoiceValidationProperties(
                FFMPEG, FFPROBE, scratch, Duration.ofSeconds(5), 2));
    }

    @Test
    void startupCheckAcceptsInstalledToolsAndRemovesTemporaryFile() {
        validator.verifyEnvironment();
        assertThat(scratch).isEmptyDirectory();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void startupCheckRejectsUsingOneToolForBothExecutables(boolean useFfmpeg) {
        // 두 도구 모두 -version은 성공하므로 각각의 역할을 버전 출력으로 확인해야 한다.
        var executable = useFfmpeg ? FFMPEG : FFPROBE;
        var misconfigured = new VoiceAudioValidator(new VoiceValidationProperties(
                executable, executable, scratch, Duration.ofSeconds(5), 2));

        assertThatThrownBy(misconfigured::verifyEnvironment)
                .isInstanceOfSatisfying(VoiceValidationException.class, error -> {
                    assertThat(error.reason()).isEqualTo(PROCESS_UNAVAILABLE);
                    assertThat(error).hasMessage("음성 검증 실패: PROCESS_UNAVAILABLE").hasNoCause();
                });
        assertThat(scratch).isEmptyDirectory();
    }

    @Test
    void startupCheckRejectsMissingExecutable() {
        var unavailable = new VoiceAudioValidator(new VoiceValidationProperties(
                FFMPEG, scratch.resolve("missing-ffprobe").toString(), scratch, Duration.ofSeconds(5), 2));

        assertThatThrownBy(unavailable::verifyEnvironment)
                .isInstanceOfSatisfying(VoiceValidationException.class, error -> {
                    assertThat(error.reason()).isEqualTo(PROCESS_UNAVAILABLE);
                    assertThat(error).hasMessageNotContaining("missing-ffprobe").hasNoCause();
                });
        assertThat(scratch).isEmptyDirectory();
    }

    @Test
    void acceptsRealOpusAtExactDurationWithoutDurationMetadata() throws Exception {
        byte[] bytes = audio("webm", "libopus", 1_440_000, true);
        assertThat(validator.validate(new ByteArrayInputStream(bytes))).isEqualTo(bytes);
        assertThat(scratch).isEmptyDirectory();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void decodesSeekHeadAfterRootVoidsWithoutChangingUpload(boolean live) throws Exception {
        byte[] clip = audio("webm", "libopus", 48_000, live);
        // FFmpeg가 만든 Segment 앞에 길이가 다른 Void를 연속 삽입한다.
        var buffer = ByteBuffer.wrap(clip);
        int segment = 0;
        while (segment <= clip.length - 4 && buffer.getInt(segment) != 0x18538067) {
            segment++;
        }
        assertThat(segment).isLessThanOrEqualTo(clip.length - 4);
        var padding = HexFormat.of().parseHex("ec80ec8100");
        var padded = ByteBuffer.allocate(clip.length + padding.length).put(clip, 0, segment)
                .put(padding).put(clip, segment, clip.length - segment).array();

        assertThat(validator.validate(new ByteArrayInputStream(padded))).isEqualTo(padded);
        assertThat(scratch).isEmptyDirectory();
    }

    @Test
    void decodesSevenOpusTracksWithShortPacketsAtExactDuration() throws Exception {
        byte[] clip = sevenShortPacketTracks(1_440_000);
        assertThat(WebmHeader.parse(clip).tracks()).isEqualTo(7);
        assertThat(validator.validate(new ByteArrayInputStream(clip))).isEqualTo(clip);
        assertThat(scratch).isEmptyDirectory();
    }

    @Test
    void rejectsOneExtraSampleEvenWithLargeFrameOutput() throws Exception {
        rejected(sevenShortPacketTracks(1_440_001), TOO_LONG);
    }

    private byte[] sevenShortPacketTracks(int samples) throws Exception {
        // 2.5ms 패킷의 framecrc 출력은 7개 트랙을 합치면 4 MiB를 넘는다.
        return media("webm", false, "-f", "lavfi", "-i", "anullsrc=r=48000:cl=mono",
                "-map", "0:a", "-map", "0:a", "-map", "0:a", "-map", "0:a",
                "-map", "0:a", "-map", "0:a", "-map", "0:a",
                "-af", "atrim=end_sample=" + samples, "-c:a", "libopus", "-frame_duration", "2.5");
    }

    @Test
    void rejectsOneSampleOverDuration() throws Exception {
        rejected(audio("webm", "libopus", 1_440_001, true), TOO_LONG);
    }

    @Test
    void rejectsOverDurationEvenWithShortDeclaredDuration() throws Exception {
        byte[] clip = audio("webm", "libopus", 1_488_000, false);
        int offset = 0;
        for (int i = 0; i + 11 <= Math.min(4096, clip.length); i++) {
            if (clip[i] == 0x44 && clip[i + 1] == (byte) 0x89 && clip[i + 2] == (byte) 0x88) {
                offset = i + 3;
                break;
            }
        }
        assertThat(offset).as("fixture Duration 필드").isPositive();
        ByteBuffer.wrap(clip, offset, Double.BYTES).putDouble(1.0);
        rejected(clip, TOO_LONG);
    }

    @Test
    void acceptsAtByteLimitAndRejectsOneByteOver() throws Exception {
        byte[] clip = audio("webm", "libopus", 4_800, true);
        int limit = VoiceAudioValidator.MAX_BYTES;
        byte[] padded = Arrays.copyOf(clip, limit);
        // 크기 미지정 Segment에 정상 EBML Void를 덧붙인다.
        ByteBuffer.wrap(padded, clip.length, 5).put((byte) 0xEC).putInt(0x10000000 | (limit - clip.length - 5));
        assertThat(validator.validate(new ByteArrayInputStream(padded))).isEqualTo(padded);
        rejected(Arrays.copyOf(padded, limit + 1), TOO_LARGE);
    }

    @Test
    void rejectsMatroskaOpusAndWebmVorbis() throws Exception {
        rejected(audio("matroska", "libopus", 4_800, false), INVALID_AUDIO);
        // libvorbis가 없는 배포판에서도 실제 Vorbis를 생성하도록 2채널 전용 내장 인코더를 사용한다.
        byte[] vorbis = media("webm", false, "-f", "lavfi", "-i", "anullsrc=r=48000:cl=stereo",
                "-t", "0.1", "-c:a", "vorbis", "-strict", "experimental");
        assertThat(WebmHeader.parse(vorbis).tracks()).isZero();
        rejected(vorbis, INVALID_AUDIO);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void acceptsWebmWithTwoOpusAudioTracks(boolean live) throws Exception {
        byte[] clip = twoOpusTracks(live);
        assertThat(WebmHeader.parse(clip).tracks()).isEqualTo(2);
        assertThat(validator.validate(new ByteArrayInputStream(clip))).isEqualTo(clip);
        assertThat(scratch).isEmptyDirectory();
    }

    @Test
    void rejectsWhenMediaToolsReportFewerTracksThanDeclared() throws Exception {
        byte[] clip = twoOpusTracks(false);
        // 정상 파일에 대해 도구 출력만 한 트랙으로 제한해 선언과의 불일치를 검증한다.
        try (var runners = mockConstruction(VoiceProcessRunner.class, (runner, _) -> {
            when(runner.run(any(), anyLong(), anyInt(), any())).thenAnswer(invocation -> {
                List<String> command = invocation.getArgument(0);
                Consumer<String> output = invocation.getArgument(3);
                if (command.contains("-show_entries")) {
                    var input = Path.of(command.get(command.indexOf("-i") + 1));
                    assertThat(input.getParent()).isEqualTo(scratch.toAbsolutePath());
                    assertThat(input).isRegularFile();
                    assertThat(Files.readAllBytes(input)).isEqualTo(clip);
                    output.accept("codec_name=opus|codec_type=audio");
                }
                else {
                    output.accept("#tb 0: 1/48000");
                    output.accept("0, 0, 0, 960, 0, 0x00000000");
                }
                return true;
            });
        })) {
            configureValidator();
            rejected(clip, INVALID_AUDIO);
            verify(runners.constructed().getFirst()).run(any(), anyLong(), anyInt(), any());
        }
    }

    @ParameterizedTest
    @EnumSource(DecodeOutcome.class)
    void reportsStorageFailureWhenDecoderTempFileCannotBeDeleted(DecodeOutcome outcome) throws Exception {
        var clip = audio("webm", "libopus", 4_800, true);
        try (var decoder = new VoiceDecoderCleanupFixture(scratch, outcome, true)) {
            assertThatThrownBy(() -> decoder.validate(clip))
                    .isInstanceOfSatisfying(VoiceValidationException.class, error -> {
                        assertThat(error.reason()).isEqualTo(TEMP_STORAGE_FAILED);
                        assertThat(error).hasMessage("음성 검증 실패: TEMP_STORAGE_FAILED").hasNoCause();
                    });
            assertThat(decoder.leftover()).isDirectory();
            decoder.recover();
            decoder.validate(clip);
            assertThat(scratch).isEmptyDirectory();
        }
    }

    @Test
    void rejectsWebmWithOpusAndVp8AndReturnsValidationSlot() throws Exception {
        byte[] mixed = media("webm", false, "-f", "lavfi", "-i", "anullsrc=r=48000:cl=mono",
                "-f", "lavfi", "-i", "color=c=black:s=32x32:r=10", "-map", "0:a", "-map", "1:v",
                "-t", "0.2", "-c:a", "libopus", "-c:v", "libvpx");
        assertThat(WebmHeader.parse(mixed).tracks()).isZero();
        rejected(mixed, INVALID_AUDIO);
        rejected(mixed, INVALID_AUDIO);
        byte[] valid = audio("webm", "libopus", 4_800, false);
        assertThat(validator.validate(new ByteArrayInputStream(valid))).isEqualTo(valid);
        assertThat(scratch).isEmptyDirectory();
    }

    @Test
    void rejectsVideoOnlyWebm() throws Exception {
        rejected(media("webm", false, "-f", "lavfi", "-i", "color=c=black:s=32x32:r=10",
                "-t", "0.2", "-c:v", "libvpx"), INVALID_AUDIO);
    }

    @Test
    void rejectsWebmWithoutDeclaredTracks() {
        // WebM DocType, 빈 Tracks와 시간 정보만 있는 Cluster를 사용한다.
        byte[] noTracks = HexFormat.of().parseHex("1a45dfa3874282847765626d185380678d1654ae6b801f43b67583e78100");
        rejected(noTracks, INVALID_AUDIO);
    }

    @Test
    void rejectsTruncatedLiveWebmAndEmptyInput() throws Exception {
        byte[] clip = audio("webm", "libopus", 48_000, true);
        rejected(Arrays.copyOf(clip, clip.length - 4), INVALID_AUDIO);
        rejected(new byte[0], INVALID_AUDIO);
    }

    @Test
    void removesTemporaryInputWhenBinaryCannotStart() throws Exception {
        byte[] clip = audio("webm", "libopus", 4_800, false);
        var unavailable = new VoiceAudioValidator(new VoiceValidationProperties(
                fixtures.resolve("private-executable-name").toString(), FFPROBE, scratch, Duration.ofSeconds(5), 1));
        assertThatThrownBy(() -> unavailable.validate(new ByteArrayInputStream(clip)))
                .isInstanceOfSatisfying(VoiceValidationException.class, error -> {
                    assertThat(error.reason()).isEqualTo(PROCESS_UNAVAILABLE);
                    assertThat(error).hasMessageNotContaining("private-executable-name").hasNoCause();
                });
        assertThat(scratch).isEmptyDirectory();
    }

    @Test
    void removesTemporaryInputWhenBudgetExpires() throws Exception {
        byte[] clip = audio("webm", "libopus", 4_800, false);
        var expired = new VoiceAudioValidator(new VoiceValidationProperties(
                FFMPEG, FFPROBE, scratch, Duration.ofNanos(1), 1));
        assertThatThrownBy(() -> expired.validate(new ByteArrayInputStream(clip)))
                .isInstanceOfSatisfying(VoiceValidationException.class,
                        error -> assertThat(error.reason()).isEqualTo(PROCESS_TIMEOUT));
        assertThat(scratch).isEmptyDirectory();
    }

    private void rejected(byte[] bytes, VoiceValidationException.Reason reason) {
        assertThatThrownBy(() -> validator.validate(new ByteArrayInputStream(bytes)))
                .isInstanceOfSatisfying(VoiceValidationException.class, error -> assertThat(error.reason()).isEqualTo(reason));
        assertThat(scratch).isEmptyDirectory();
    }

    private byte[] audio(String format, String codec, int samples, boolean live) throws Exception {
        return media(format, live, "-f", "lavfi", "-i", "anullsrc=r=48000:cl=mono",
                "-af", "atrim=end_sample=" + samples, "-c:a", codec);
    }

    private byte[] twoOpusTracks(boolean live) throws Exception {
        return media("webm", live, "-f", "lavfi", "-i", "anullsrc=r=48000:cl=mono",
                "-map", "0:a", "-map", "0:a", "-t", "0.2", "-c:a", "libopus");
    }

    private byte[] media(String format, boolean live, String... tracks) throws Exception {
        Path file = Files.createTempFile(fixtures, "synthetic-", ".webm");
        var command = new ArrayList<>(List.of(FFMPEG, "-nostdin", "-v", "error", "-y"));
        command.addAll(List.of(tracks));
        command.addAll(List.of("-f", format));
        if (live) {
            command.addAll(List.of("-live", "1"));
        }
        command.add(file.toString());
        var process = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        try {
            assertThat(process.waitFor(15, TimeUnit.SECONDS)).as("합성 fixture 생성 제한").isTrue();
            assertThat(process.exitValue()).as("FFmpeg fixture 생성 종료 코드").isZero();
        }
        finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
        return Files.readAllBytes(file);
    }
}
