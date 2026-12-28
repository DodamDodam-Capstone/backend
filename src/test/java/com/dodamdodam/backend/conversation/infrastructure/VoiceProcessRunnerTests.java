package com.dodamdodam.backend.conversation.infrastructure;

import static com.dodamdodam.backend.conversation.exception.VoiceValidationException.Reason.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.dodamdodam.backend.conversation.exception.VoiceValidationException;
import java.net.URISyntaxException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class VoiceProcessRunnerTests {

    private final VoiceProcessRunner runner = new VoiceProcessRunner();

    @Test
    void timesOutAndReapsHangingProcess() {
        var pid = new AtomicLong();
        assertThatThrownBy(() -> runner.run(child("hang"), deadline(3), line -> pid.set(Long.parseLong(line))))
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
                runner.run(child("hang"), deadline(10), line -> {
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
        assertThatThrownBy(() -> runner.run(child("flood"), deadline(5), _ -> {}))
                .isInstanceOfSatisfying(VoiceValidationException.class, error -> {
                    assertThat(error.reason()).isEqualTo(PROCESS_OUTPUT_LIMIT);
                    assertThat(error).hasMessageNotContaining("sample-private-data").hasNoCause();
                });
    }

    @Test
    void readsBothStreamsButOnlyDeliversStdout() {
        var lines = new ArrayList<String>();
        assertThat(runner.run(child("stderr"), deadline(5), lines::add)).isFalse();
        assertThat(lines).containsExactly("public-result");
    }

    @Test
    void checksFirstLineWithoutApplyingLineLimitToBuildDetails() {
        assertThat(runner.runCheckingFirstLine(child("version"), deadline(5), "test-tool version 1"::equals)).isTrue();
    }

    private long deadline(int seconds) {
        return System.nanoTime() + Duration.ofSeconds(seconds).toNanos();
    }

    private List<String> child(String behavior) {
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        // Windows에서도 셸을 거치지 않고 같은 JVM을 직접 실행한다.
        if (System.getProperty("os.name").startsWith("Windows")) {
            java = java.resolveSibling("java.exe");
        }
        try {
            var classes = Path.of(Child.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            return List.of(java.toString(), "-cp", classes.toString(), Child.class.getName(), behavior);
        }
        catch (URISyntaxException failure) {
            throw new AssertionError(failure);
        }
    }

    public static class Child {
        static void main(String[] args) throws InterruptedException {
            switch (args[0]) {
                case "hang" -> {
                    System.out.println(ProcessHandle.current().pid());
                    Thread.sleep(30_000);
                }
                case "flood" -> System.out.print("sample-private-data".repeat(100_000));
                case "version" -> {
                    System.out.println("test-tool version 1");
                    System.out.println("build options ".repeat(100));
                }
                case "stderr" -> {
                    System.err.print("sample-private-data".repeat(100_000));
                    System.out.println("public-result");
                }
                default -> throw new IllegalArgumentException();
            }
        }
    }
}
