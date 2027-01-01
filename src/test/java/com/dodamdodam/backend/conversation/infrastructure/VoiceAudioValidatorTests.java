package com.dodamdodam.backend.conversation.infrastructure;

import static com.dodamdodam.backend.conversation.exception.VoiceValidationException.Reason.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.dodamdodam.backend.conversation.exception.VoiceValidationException;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HexFormat;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class VoiceAudioValidatorTests {

    private static final String WEBM_HEADER = "1a45dfa3874282847765626d";
    private static final String OPUS_TRACKS = "1654ae6b8dae8b8381028686415f4f505553";
    private static final String OPEN_CLUSTER = "1f43b675ffe78100";

    @TempDir Path temp;

    @Test
    void rejectsOversizeBeforeParsingOrLaunching() {
        var audio = new ByteArrayInputStream(new byte[VoiceAudioValidator.MAX_BYTES + 100]);
        assertThatThrownBy(() -> validator().validate(audio)).isInstanceOfSatisfying(
                VoiceValidationException.class, error -> assertThat(error.reason()).isEqualTo(TOO_LARGE));
        assertThat(audio.available()).isEqualTo(99);
        assertThat(temp).isEmptyDirectory();
    }

    @ParameterizedTest
    @ValueSource(strings = {"92", "ff"})
    void readsOpusDeclarationsInSizedAndOpenSegments(String segmentSize) {
        byte[] audio = HexFormat.of().parseHex(WEBM_HEADER + "18538067" + segmentSize + OPUS_TRACKS);
        assertThat(WebmHeader.declaredOpusTracks(audio)).isEqualTo(1);
    }

    @Test
    void readsConsecutiveOpenClustersWithoutLosingTrackDeclarations() {
        byte[] audio = HexFormat.of().parseHex(WEBM_HEADER + "18538067ff" + OPUS_TRACKS + OPEN_CLUSTER + OPEN_CLUSTER);
        assertThat(WebmHeader.declaredOpusTracks(audio)).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"92", "ff"})
    void permitsRootVoidBeforeSegment(String size) {
        var bytes = HexFormat.of().parseHex(WEBM_HEADER + "ec80ec8100" + "18538067" + size + OPUS_TRACKS);
        assertThat(WebmHeader.declaredOpusTracks(bytes)).isOne();
    }

    @Test
    void permitsTrailingVoidOutsideSizedSegment() {
        byte[] audio = HexFormat.of().parseHex(WEBM_HEADER + "1853806792" + OPUS_TRACKS + "ec8100");
        assertThat(WebmHeader.declaredOpusTracks(audio)).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "1a45dfa38b4282886d6174726f736b6118538067ff" + OPUS_TRACKS,
            "1a45dfa38e4282847765626d4282847765626d18538067ff" + OPUS_TRACKS,
            WEBM_HEADER + "ec8200",
            WEBM_HEADER + "ecff18538067ff" + OPUS_TRACKS,
            WEBM_HEADER + "1853806792" + OPUS_TRACKS + "ec8018538067ff" + OPUS_TRACKS,
            WEBM_HEADER + "1853806793" + OPUS_TRACKS,
            "1a45dfa3874282847765",
            WEBM_HEADER + "18538067ff1654ae6b80",
            WEBM_HEADER + "18538067ff1654ae6b85ae83838102",
            WEBM_HEADER + "1853806792" + OPUS_TRACKS + "ec8200",
            WEBM_HEADER + "18538067ff" + OPUS_TRACKS + OPEN_CLUSTER + OPUS_TRACKS,
            WEBM_HEADER + "18538067ff" + OPUS_TRACKS + "1f43b675ffe78200"
    })
    void rejectsInvalidTrackDeclarationsAndContainerBoundaries(String header) {
        assertThat(WebmHeader.declaredOpusTracks(HexFormat.of().parseHex(header))).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"codec_name=opus|codec_type=audio", "codec_type=audio|codec_name=opus"})
    void acceptsNamedOpusAudioFieldsInEitherOrder(String track) {
        VoiceAudioValidator.requireOpusAudioTrack(track);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "codec_name=opus", "codec_type=audio", "codec_name=unknown|codec_type=audio",
            "codec_name=vorbis|codec_type=audio", "codec_name=vp8|codec_type=video",
            "codec_name=webvtt|codec_type=subtitle", "codec_name=opus|codec_type=data",
            "codec_name=opus|codec_type=attachment", "codec_name=opus|codec_type=audio|codec_type=video"})
    void rejectsOtherTracksAndIncompleteProbeFields(String track) {
        assertThatThrownBy(() -> VoiceAudioValidator.requireOpusAudioTrack(track)).isInstanceOfSatisfying(
                VoiceValidationException.class, error -> assertThat(error.reason()).isEqualTo(INVALID_AUDIO));
    }

    @Test
    void rejectsOverLimitSamplesEvenWhenTimestampsOverlap() {
        var duration = new DecodedVoiceDuration(1);
        duration.accept("#tb 0: 1/48000");
        duration.accept("0, 0, 0, 1440000, 0, 0x00000000");
        duration.requireDecodedAudio();
        assertThatThrownBy(() -> duration.accept("0, 0, 0, 1, 0, 0x00000000")).isInstanceOfSatisfying(
                VoiceValidationException.class, error -> assertThat(error.reason()).isEqualTo(TOO_LONG));
    }

    @Test
    void rejectsLargeTimelineGapsEvenWithFewSamples() {
        var duration = new DecodedVoiceDuration(1);
        duration.accept("#tb 0: 1/48000");
        duration.accept("0, 0, 0, 960, 0, 0x00000000");
        assertThatThrownBy(() -> duration.accept("0, 1440000, 1440000, 960, 0, 0x00000000"))
                .isInstanceOfSatisfying(VoiceValidationException.class,
                        error -> assertThat(error.reason()).isEqualTo(TOO_LONG));
    }

    @Test
    void rejectsConcurrentWorkAndReturnsTheSlotAfterFailure() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var validator = validator();
        var blocked = new InputStream() {
            @Override
            public int read() {
                entered.countDown();
                try {
                    if (release.await(5, TimeUnit.SECONDS)) {
                        return -1;
                    }
                    throw new AssertionError("입력 대기 해제 시간 초과");
                }
                catch (InterruptedException failure) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(failure);
                }
            }
        };
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = executor.submit(() -> {
                assertThatThrownBy(() -> validator.validate(blocked)).isInstanceOfSatisfying(
                        VoiceValidationException.class, error -> assertThat(error.reason()).isEqualTo(INVALID_AUDIO));
            });
            try {
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> validator.validate(InputStream.nullInputStream())).isInstanceOfSatisfying(
                        VoiceValidationException.class, error -> assertThat(error.reason()).isEqualTo(PROCESS_BUSY));
            }
            finally {
                release.countDown();
            }
            first.get(5, TimeUnit.SECONDS);
        }
        assertThatThrownBy(() -> validator.validate(InputStream.nullInputStream())).isInstanceOfSatisfying(
                VoiceValidationException.class, error -> assertThat(error.reason()).isEqualTo(INVALID_AUDIO));
    }

    private VoiceAudioValidator validator() {
        return new VoiceAudioValidator(new VoiceValidationProperties(
                "unused-ffmpeg", "unused-ffprobe", temp, Duration.ofSeconds(5), 1));
    }
}
