package com.dodamdodam.backend.conversation.infrastructure;

import static com.dodamdodam.backend.conversation.exception.VoiceValidationException.Reason.*;

import com.dodamdodam.backend.conversation.exception.VoiceValidationException;
import jakarta.annotation.PostConstruct;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

/** 신규 발화 접수 전에 WebM/Opus 원본을 검증한다. */
@Component
@EnableConfigurationProperties(VoiceValidationProperties.class)
public class VoiceAudioValidator {

    public static final int MAX_BYTES = 10 * 1024 * 1024;
    private static final String MAX_ALLOCATION = "33554432";
    private final VoiceValidationProperties properties;
    private final VoiceProcessRunner processes = new VoiceProcessRunner();
    private final Semaphore slots;

    /** 설정한 동시성 한도로 파일과 프로세스 사용량을 함께 제한한다. */
    VoiceAudioValidator(VoiceValidationProperties properties) {
        this.properties = properties;
        slots = new Semaphore(properties.maxConcurrent());
    }

    /** 지정한 각 경로의 미디어 도구와 임시 저장 경로를 기동 시 확인한다. */
    @PostConstruct
    void verifyEnvironment() {
        requireTool(properties.ffprobe(), "ffprobe");
        requireTool(properties.ffmpeg(), "ffmpeg");
        try (var file = createTempFile()) {
            // 실제 임시 파일 생성·삭제로 실행 계정의 권한을 확인한다.
        }
    }

    /** 실행 파일명과 관계없이 버전 출력의 첫 줄로 기대한 도구인지 확인한다. */
    private void requireTool(String executable, String tool) {
        var bannerPrefix = tool + " version ";
        if (!processes.runCheckingFirstLine(List.of(executable, "-v", "error", "-version"),
                System.nanoTime() + Duration.ofSeconds(5).toNanos(), line -> line.startsWith(bannerPrefix))) {
            throw new VoiceValidationException(PROCESS_UNAVAILABLE);
        }
    }

    /** 크기가 제한된 원본을 읽고 검증 후 그대로 돌려준다. 스트림은 호출자가 닫는다. */
    public byte[] validate(InputStream audio) {
        acquireSlot();
        try {
            byte[] bytes = readBounded(audio);
            validateContent(bytes);
            return bytes;
        }
        finally {
            slots.release();
        }
    }

    /** 멱등 키 선확인에 사용한 원본으로 새 발화의 디코딩을 수행한다. */
    public void validate(byte[] bytes) {
        if (bytes.length > MAX_BYTES) {
            throw new VoiceValidationException(TOO_LARGE);
        }
        acquireSlot();
        try {
            validateContent(bytes);
        }
        finally {
            slots.release();
        }
    }

    /** 검증 시작 전에 임시 파일과 프로세스의 동시 사용량을 제한한다. */
    private void acquireSlot() {
        if (!slots.tryAcquire()) {
            throw new VoiceValidationException(PROCESS_BUSY);
        }
    }

    /** 원본과 프로브의 트랙 선언을 대조한 뒤 실제 디코딩을 검증한다. */
    private void validateContent(byte[] bytes) {
        var header = WebmHeader.parse(bytes);
        if (header.tracks() == 0) {
            throw new VoiceValidationException(INVALID_AUDIO);
        }
        try (var file = createTempFile()) {
            write(file.path(), bytes, header);
            long deadline = System.nanoTime() + properties.timeout().toNanos();
            probe(file.path(), deadline, header.tracks());
            decode(file.path(), deadline, header.tracks());
        }
        catch (VoiceValidationException failure) {
            // 입력 오류와 함께 발생한 임시 파일 삭제 실패도 저장 장애로 전달한다.
            for (var suppressed : failure.getSuppressed()) {
                if (suppressed instanceof VoiceValidationException cleanup && cleanup.reason() == TEMP_STORAGE_FAILED) {
                    throw cleanup;
                }
            }
            throw failure;
        }
    }

    /** 멱등 키 조회 전에 크기를 제한하며 초과 여부를 판정하는 한 바이트까지만 읽는다. */
    public byte[] readBounded(InputStream audio) {
        try {
            byte[] bytes = audio.readNBytes(MAX_BYTES + 1);
            if (bytes.length > MAX_BYTES) {
                throw new VoiceValidationException(TOO_LARGE);
            }
            return bytes;
        }
        catch (IOException ignored) {
            throw new VoiceValidationException(INPUT_READ_FAILED);
        }
    }

    /** 프로브가 보고한 모든 트랙의 형식과 개수를 원본의 Opus 선언과 대조한다. */
    private void probe(Path file, long deadline, int declaredTracks) {
        var tracks = new AtomicInteger();
        boolean success = processes.run(List.of(properties.ffprobe(), "-v", "error", "-max_alloc", MAX_ALLOCATION,
                "-protocol_whitelist", "file", "-f", "matroska", "-show_entries", "stream=codec_name,codec_type",
                "-of", "compact=p=0:nk=0", "-i", file.toString()), deadline, 1, line -> {
                    requireOpusAudioTrack(line);
                    tracks.incrementAndGet();
                });
        if (!success || tracks.get() != declaredTracks) {
            throw new VoiceValidationException(INVALID_AUDIO);
        }
    }

    /** ffprobe의 트랙 한 줄에 필드 순서와 관계없이 두 필드가 정확히 있어야 한다. */
    static void requireOpusAudioTrack(String line) {
        boolean opusAudio = line.equals("codec_name=opus|codec_type=audio")
                || line.equals("codec_type=audio|codec_name=opus");
        if (!opusAudio) {
            throw new VoiceValidationException(INVALID_AUDIO);
        }
    }

    /** 실제 디코딩 결과의 프레임 정보만 읽으며 음성 출력 파일을 만들지 않는다. */
    private void decode(Path file, long deadline, int tracks) {
        var duration = new DecodedVoiceDuration(tracks);
        // WebM demuxer가 Opus 패킷 경계를 제공한다. 중복 파서는 정상 끝 패딩도 오류로 기록할 수 있다.
        boolean success = processes.run(List.of(properties.ffmpeg(), "-hide_banner", "-nostdin", "-nostats",
                "-v", "error", "-xerror", "-max_alloc", MAX_ALLOCATION, "-filter_threads", "1",
                "-protocol_whitelist", "file", "-threads", "1", "-copyts", "-fflags", "+noparse+nofillin", "-f", "matroska",
                "-i", file.toString(), "-map", "0:a", "-vn", "-sn", "-dn", "-c:a", "pcm_s16le", "-ar", "48000",
                "-threads:a", "1", "-avoid_negative_ts", "disabled", "-f", "framecrc", "pipe:1"),
                deadline, tracks, duration::accept);
        if (!success) {
            throw new VoiceValidationException(INVALID_AUDIO);
        }
        duration.requireDecodedAudio();
    }

    /** FFmpeg의 SeekHead 위치 계산을 위해 검증용 사본에서만 Segment 바깥의 Void를 제외한다. */
    private void write(Path file, byte[] bytes, WebmHeader header) {
        try (var output = Files.newOutputStream(file)) {
            output.write(bytes, 0, header.headerEnd());
            output.write(bytes, header.segmentStart(), header.segmentEnd() - header.segmentStart());
        }
        catch (IOException | SecurityException ignored) {
            throw new VoiceValidationException(TEMP_STORAGE_FAILED);
        }
    }

    /** 업로드 이름을 사용하지 않고 운영체제가 생성한 경로를 사용한다. */
    private TempAudio createTempFile() {
        try {
            return new TempAudio(Files.createTempFile(properties.tempDirectory().toAbsolutePath(), "voice-", ".webm"));
        }
        catch (IOException | SecurityException ignored) {
            throw new VoiceValidationException(TEMP_STORAGE_FAILED);
        }
    }

    private record TempAudio(Path path) implements AutoCloseable {

        /** 정상·실패·취소 시 원본 임시 파일을 삭제한다. */
        @Override
        public void close() {
            try {
                Files.deleteIfExists(path);
            }
            catch (IOException | SecurityException ignored) {
                throw new VoiceValidationException(TEMP_STORAGE_FAILED);
            }
        }
    }
}
