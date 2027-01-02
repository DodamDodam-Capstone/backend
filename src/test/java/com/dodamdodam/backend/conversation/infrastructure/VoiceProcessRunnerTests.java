package com.dodamdodam.backend.conversation.infrastructure;

import static com.dodamdodam.backend.conversation.exception.VoiceValidationException.Reason.*;
import static com.dodamdodam.backend.conversation.infrastructure.VoiceToolExitFixture.child;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.dodamdodam.backend.conversation.exception.VoiceValidationException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class VoiceProcessRunnerTests {

    private final VoiceProcessRunner runner = new VoiceProcessRunner();

    @Test
    void timesOutAndReapsHangingProcess() {
        var pid = new AtomicLong();
        assertThatThrownBy(() -> runner.run(child("hang"), deadline(3), 1, line -> pid.set(Long.parseLong(line))))
                .isInstanceOfSatisfying(VoiceValidationException.class,
                        error -> assertThat(error.reason()).isEqualTo(PROCESS_TIMEOUT));
        assertThat(pid.get()).isPositive();
        assertThat(ProcessHandle.of(pid.get()).map(ProcessHandle::isAlive).orElse(false)).isFalse();
    }

    @Test
    void cancelsAndReapsProcessWhilePreservingInterruptStatus() throws Exception {
        var pid = new AtomicLong();
        var started = new CountDownLatch(1);
        var failure = new AtomicReference<VoiceValidationException>();
        var interrupted = new AtomicBoolean();
        Thread worker = Thread.startVirtualThread(() -> {
            try {
                runner.run(child("hang"), deadline(10), 1, line -> {
                    pid.set(Long.parseLong(line));
                    started.countDown();
                });
            }
            catch (VoiceValidationException exception) {
                failure.set(exception);
                interrupted.set(Thread.currentThread().isInterrupted());
            }
        });
        try {
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        }
        finally {
            worker.interrupt();
            worker.join(Duration.ofSeconds(5));
        }
        assertThat(worker.isAlive()).isFalse();
        assertThat(failure.get()).isNotNull();
        assertThat(failure.get().reason()).isEqualTo(PROCESS_INTERRUPTED);
        assertThat(interrupted.get()).isTrue();
        assertThat(ProcessHandle.of(pid.get()).map(ProcessHandle::isAlive).orElse(false)).isFalse();
    }

    @Test
    void rejectsUnboundedLineWithoutIncludingItsContents() {
        assertThatThrownBy(() -> runner.run(child("flood"), deadline(5), 1, _ -> {}))
                .isInstanceOfSatisfying(VoiceValidationException.class, error -> {
                    assertThat(error.reason()).isEqualTo(PROCESS_OUTPUT_LIMIT);
                    assertThat(error).hasMessageNotContaining("sample-private-data").hasNoCause();
                });
    }

    @Test
    void scalesOnlyFrameOutputAndKeepsDiagnosticLimitFixed() {
        assertThatThrownBy(() -> runner.run(child("frames"), deadline(5), 1, _ -> {}))
                .isInstanceOfSatisfying(VoiceValidationException.class,
                        error -> assertThat(error.reason()).isEqualTo(PROCESS_OUTPUT_LIMIT));
        assertThat(runner.run(child("frames"), deadline(5), 2, _ -> {})).isTrue();
        assertThatThrownBy(() -> runner.run(child("diagnostics"), deadline(5), 2, _ -> {}))
                .isInstanceOfSatisfying(VoiceValidationException.class,
                        error -> assertThat(error.reason()).isEqualTo(PROCESS_OUTPUT_LIMIT));
    }

    @Test
    void readsBothStreamsButOnlyDeliversStdout() {
        var lines = new ArrayList<String>();
        assertThat(runner.run(child("stderr"), deadline(5), 1, lines::add)).isFalse();
        assertThat(lines).containsExactly("public-result");
    }

    @Test
    void checksFirstLineWithoutApplyingLineLimitToBuildDetails() {
        assertThat(runner.runCheckingFirstLine(child("version"), deadline(5), "test-tool version 1"::equals)).isTrue();
    }

    @EnabledOnOs(OS.LINUX)
    @ParameterizedTest
    @ValueSource(strings = {"", "public-result\n", "public-result\ntruncated-record"})
    void detectsExit137BeforeValidatingTheFinalRecord(String output, @TempDir Path scratch) throws Exception {
        var pidFile = scratch.resolve("process-id");
        var lines = new ArrayList<String>();
        assertThatThrownBy(() -> runner.run(child("exit", "137", output, pidFile.toString()), deadline(5), 1, line -> {
            if (!"public-result".equals(line)) {
                throw new VoiceValidationException(INVALID_AUDIO);
            }
            lines.add(line);
        })).isInstanceOfSatisfying(VoiceValidationException.class, error -> {
            assertThat(error.reason()).isEqualTo(PROCESS_UNAVAILABLE);
            assertThat(error).hasMessage("음성 검증 실패: PROCESS_UNAVAILABLE").hasNoCause();
        });
        assertThat(lines).hasSize(output.isEmpty() ? 0 : 1);
        var pid = Long.parseLong(Files.readString(pidFile));
        assertThat(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)).isFalse();
    }

    @DisabledOnOs(OS.LINUX)
    @Test
    void keepsExit137AsAnOrdinaryFailureOutsideLinux() {
        assertThat(runner.run(child("exit", "137", "", ""), deadline(5), 1, _ -> {})).isFalse();
    }

    @Test
    void validatesTheFinalRecordWithoutANewlineAfterSuccessfulExit() {
        var lines = new ArrayList<String>();
        assertThat(runner.run(child("exit", "0", "public-result", ""), deadline(5), 1, lines::add)).isTrue();
        assertThat(lines).containsExactly("public-result");
    }

    @Test
    void reapsProcessAfterACompleteRecordFailsValidation() {
        var pid = new AtomicLong();
        assertThatThrownBy(() -> runner.run(child("hang"), deadline(5), 1, line -> {
            pid.set(Long.parseLong(line));
            throw new VoiceValidationException(TOO_LONG);
        })).isInstanceOfSatisfying(VoiceValidationException.class, error -> assertThat(error.reason()).isEqualTo(TOO_LONG));
        assertThat(pid.get()).isPositive();
        assertThat(ProcessHandle.of(pid.get()).map(ProcessHandle::isAlive).orElse(false)).isFalse();
    }

    private long deadline(int seconds) {
        return System.nanoTime() + Duration.ofSeconds(seconds).toNanos();
    }
}
