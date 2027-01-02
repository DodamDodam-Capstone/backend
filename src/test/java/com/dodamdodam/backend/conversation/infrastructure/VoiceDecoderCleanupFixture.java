package com.dodamdodam.backend.conversation.infrastructure;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.function.Consumer;

/** 모의 디코더에서 임시 파일 경로를 비어 있지 않은 디렉터리로 바꿔 삭제 실패를 재현한다. */
public final class VoiceDecoderCleanupFixture implements AutoCloseable {

    public enum DecodeOutcome { VALID, INVALID, TOO_LONG }

    private static final String BLOCKER = "voice-cleanup-test-blocker";
    private final VoiceAudioValidator validator;
    private volatile DecodeOutcome outcome;
    private volatile boolean failDeletion;
    private volatile Path leftover;

    public VoiceDecoderCleanupFixture(Path scratch, DecodeOutcome outcome, boolean failDeletion) {
        this.outcome = outcome;
        this.failDeletion = failDeletion;
        try (var runners = mockConstruction(VoiceProcessRunner.class, (runner, _) -> {
            when(runner.run(any(), anyLong(), anyInt(), any())).thenAnswer(invocation -> {
                List<String> command = invocation.getArgument(0);
                Consumer<String> output = invocation.getArgument(3);
                if (command.contains("-show_entries")) {
                    output.accept("codec_name=opus|codec_type=audio");
                    return true;
                }
                if (this.failDeletion) {
                    var input = Path.of(command.get(command.indexOf("-i") + 1));
                    Files.delete(input);
                    leftover = Files.createDirectory(input);
                    Files.createFile(leftover.resolve(BLOCKER));
                }
                if (this.outcome == DecodeOutcome.INVALID) {
                    return false;
                }
                output.accept("#tb 0: 1/48000");
                output.accept(this.outcome == DecodeOutcome.TOO_LONG ? "0,0,0,1440001,0,0x00000000" : "0,0,0,960,0,0x00000000");
                return true;
            });
        })) {
            validator = new VoiceAudioValidator(new VoiceValidationProperties("ffmpeg", "ffprobe", scratch, Duration.ofSeconds(5), 1));
        }
    }

    public void validate(byte[] bytes) {
        validator.validate(bytes);
    }

    public Path leftover() {
        return leftover;
    }

    /** 같은 검증기에서 슬롯을 다시 사용할 수 있도록 테스트 장애만 해제한다. */
    public void recover() throws IOException {
        close();
        outcome = DecodeOutcome.VALID;
        failDeletion = false;
    }

    @Override
    public void close() throws IOException {
        var directory = leftover;
        if (directory != null) {
            Files.deleteIfExists(directory.resolve(BLOCKER));
            Files.deleteIfExists(directory);
            leftover = null;
        }
    }
}
