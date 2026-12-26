package com.dodamdodam.backend.conversation.infrastructure;

import static com.dodamdodam.backend.conversation.exception.VoiceValidationException.Reason.INVALID_AUDIO;
import static com.dodamdodam.backend.conversation.exception.VoiceValidationException.Reason.TOO_LONG;

import com.dodamdodam.backend.conversation.exception.VoiceValidationException;

/** FFmpeg가 실제로 디코딩한 PCM 패킷의 샘플 수와 시간축을 검사한다. */
final class DecodedVoiceDuration {

    private static final int SAMPLE_RATE = 48_000;
    private static final long MAX_SAMPLES = 30L * SAMPLE_RATE;
    private final long[] sampleCounts;
    private final boolean[] sampleTimeBases;
    private long firstPts = Long.MAX_VALUE;
    private long lastEnd = Long.MIN_VALUE;

    /** probe로 확인한 모든 오디오 트랙의 디코딩을 검증한다. */
    DecodedVoiceDuration(int tracks) {
        this.sampleCounts = new long[tracks];
        this.sampleTimeBases = new boolean[tracks];
    }

    /** framecrc의 시간 단위와 각 PCM 패킷의 PTS·샘플 수를 읽는다. */
    void accept(String line) {
        try {
            if (line.startsWith("#tb ")) {
                String[] fields = line.substring(4).split(":", 2);
                int stream = Integer.parseInt(fields[0].strip());
                sampleTimeBases[stream] = fields[1].strip().equals("1/" + SAMPLE_RATE);
            } else if (!line.isEmpty() && !line.startsWith("#")) {
                String[] fields = line.split(",", 6);
                int stream = Integer.parseInt(fields[0].strip());
                long pts = Long.parseLong(fields[2].strip());
                long samples = Long.parseLong(fields[3].strip());
                countPacket(stream, pts, samples);
            }
        }
        catch (NumberFormatException | IndexOutOfBoundsException | ArithmeticException ignored) {
            throw new VoiceValidationException(INVALID_AUDIO);
        }
    }

    /** 샘플 수와 시간축을 모두 적용해 중복 PTS 또는 공백으로 제한을 우회하지 못하게 한다. */
    private void countPacket(int stream, long pts, long samples) {
        if (!sampleTimeBases[stream] || samples <= 0) {
            throw new VoiceValidationException(INVALID_AUDIO);
        }
        sampleCounts[stream] = Math.addExact(sampleCounts[stream], samples);
        firstPts = Math.min(firstPts, pts);
        lastEnd = Math.max(lastEnd, Math.addExact(pts, samples));
        // WebM 밀리초 PTS 반올림만 보정하며 실제 샘플 수에는 허용 오차를 적용하지 않는다.
        if (sampleCounts[stream] > MAX_SAMPLES
                || Math.subtractExact(lastEnd, firstPts) > MAX_SAMPLES + SAMPLE_RATE / 1_000) {
            throw new VoiceValidationException(TOO_LONG);
        }
    }

    /** 모든 오디오 트랙에서 PCM이 생성됐는지 확인한다. */
    void requireDecodedAudio() {
        for (long samples : sampleCounts) {
            if (samples == 0) {
                throw new VoiceValidationException(INVALID_AUDIO);
            }
        }
    }
}
