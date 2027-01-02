package com.dodamdodam.backend.conversation.infrastructure;

import static com.dodamdodam.backend.conversation.exception.VoiceValidationException.Reason.*;

import com.dodamdodam.backend.conversation.exception.VoiceValidationException;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Predicate;

/** 미디어 도구의 출력을 제한하고 기한 또는 취소 시 프로세스를 회수한다. */
final class VoiceProcessRunner {

    private static final int MAX_OUTPUT = 4 * 1024 * 1024;
    private static final int MAX_LINE = 1024;
    private static final int LINUX_TOOL_FAILURE_EXIT_CODE = 137;
    private static final boolean LINUX = "Linux".equals(System.getProperty("os.name"));

    /** framecrc 출력량은 검증한 트랙 수에 비례한다. 진단 출력과 줄 길이는 고정 한도를 유지한다. */
    boolean run(List<String> command, long deadline, int outputStreams, Consumer<String> stdout) {
        return run(command, deadline, stdout, false, (long) MAX_OUTPUT * outputStreams);
    }

    /** 첫 줄로 도구를 확인하고 이후 빌드 정보는 기존 총출력 한도 안에서 버린다. */
    boolean runCheckingFirstLine(List<String> command, long deadline, Predicate<String> matches) {
        var matched = new AtomicBoolean();
        return run(command, deadline, line -> matched.set(matches.test(line)), true, MAX_OUTPUT) && matched.get();
    }

    /** 전체 스트림을 기한 안에 소비하고 종료 상태와 stderr를 확인한다. */
    private boolean run(List<String> command, long deadline, Consumer<String> stdout, boolean firstLineOnly, long stdoutLimit) {
        Process process = start(command, deadline);
        var output = new FutureTask<>(() -> readOutput(process.getInputStream(), stdout, firstLineOnly, stdoutLimit));
        var errors = new FutureTask<>(() -> readOutput(process.getErrorStream(), null, false, MAX_OUTPUT));
        try {
            process.getOutputStream().close();
            Thread.startVirtualThread(output);
            Thread.startVirtualThread(errors);
            var captured = output.get(remaining(deadline), TimeUnit.NANOSECONDS);
            boolean hasError = errors.get(remaining(deadline), TimeUnit.NANOSECONDS).hasBytes();
            if (!process.waitFor(remaining(deadline), TimeUnit.NANOSECONDS)) {
                throw new VoiceValidationException(PROCESS_TIMEOUT);
            }
            // 회수하기 전에 확인한 Linux 137은 원인을 단정하지 않고 실행 장애로 분류한다.
            int exitCode = process.exitValue();
            if (LINUX && exitCode == LINUX_TOOL_FAILURE_EXIT_CODE) {
                throw new VoiceValidationException(PROCESS_UNAVAILABLE);
            }
            if (exitCode == 0 && captured.trailingLine() != null) {
                remaining(deadline);
                validateTrailingLine(stdout, captured.trailingLine());
            }
            return exitCode == 0 && !hasError;
        }
        catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
            throw new VoiceValidationException(PROCESS_INTERRUPTED);
        }
        catch (TimeoutException ignored) {
            throw new VoiceValidationException(PROCESS_TIMEOUT);
        }
        catch (ExecutionException failure) {
            if (failure.getCause() instanceof VoiceValidationException validation) {
                throw validation;
            }
            throw new VoiceValidationException(PROCESS_UNAVAILABLE);
        }
        catch (IOException ignored) {
            throw new VoiceValidationException(PROCESS_UNAVAILABLE);
        }
        finally {
            try {
                stop(process);
            }
            finally {
                output.cancel(true);
                errors.cancel(true);
            }
        }
    }

    /** 셸과 FFREPORT를 사용하지 않고 현재 기한 내에서만 실행한다. */
    private Process start(List<String> command, long deadline) {
        remaining(deadline);
        if (Thread.currentThread().isInterrupted()) {
            throw new VoiceValidationException(PROCESS_INTERRUPTED);
        }
        try {
            var builder = new ProcessBuilder(command);
            builder.environment().remove("FFREPORT");
            builder.environment().put("AV_LOG_FORCE_NOCOLOR", "1");
            return builder.start();
        }
        catch (IOException | SecurityException ignored) {
            throw new VoiceValidationException(PROCESS_UNAVAILABLE);
        }
    }

    /** 완료된 stdout 줄을 전달하고, 줄바꿈 없이 끝난 마지막 줄은 종료 상태 확인까지 보류한다. */
    private StreamOutput readOutput(InputStream stream, Consumer<String> consumer, boolean firstLineOnly, long limit) throws IOException {
        try (var input = new BufferedInputStream(stream)) {
            byte[] line = consumer == null ? null : new byte[MAX_LINE];
            int length = 0;
            long total = 0;
            for (int value; (value = input.read()) != -1;) {
                if (++total > limit) {
                    throw new VoiceValidationException(PROCESS_OUTPUT_LIMIT);
                }
                if (line == null) {
                    continue;
                }
                if (value == '\n') {
                    consumer.accept(new String(line, 0, length, StandardCharsets.US_ASCII).strip());
                    length = 0;
                    if (firstLineOnly) {
                        line = null;
                    }
                } else {
                    if (length == line.length) {
                        throw new VoiceValidationException(PROCESS_OUTPUT_LIMIT);
                    }
                    line[length++] = (byte) value;
                }
            }
            var trailingLine = length > 0 ? new String(line, 0, length, StandardCharsets.US_ASCII).strip() : null;
            return new StreamOutput(total > 0, trailingLine);
        }
    }

    /** 직접 전달하는 마지막 줄에도 출력 작업과 같은 예외 분류를 적용한다. */
    private void validateTrailingLine(Consumer<String> stdout, String trailingLine) {
        try {
            stdout.accept(trailingLine);
        }
        catch (VoiceValidationException failure) {
            throw failure;
        }
        catch (RuntimeException ignored) {
            throw new VoiceValidationException(PROCESS_UNAVAILABLE);
        }
    }

    /** probe와 decode가 같은 실행 기한을 소비한다. */
    private long remaining(long deadline) {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) {
            throw new VoiceValidationException(PROCESS_TIMEOUT);
        }
        return remaining;
    }

    /** 취소 플래그를 보존하면서 자식 프로세스까지 종료를 확인한다. */
    private void stop(Process process) {
        var handles = process.descendants().toList();
        handles.forEach(ProcessHandle::destroyForcibly);
        if (process.isAlive()) {
            process.destroyForcibly();
        }
        boolean interrupted = Thread.interrupted();
        long cleanupDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        try {
            awaitStopped(process.toHandle(), cleanupDeadline);
            for (var handle : handles) {
                awaitStopped(handle, cleanupDeadline);
            }
        }
        finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** 종료 확인에도 상한을 적용한다. */
    private void awaitStopped(ProcessHandle handle, long deadline) {
        if (!handle.isAlive()) {
            return;
        }
        try {
            handle.onExit().get(Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        }
        catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
            throw new VoiceValidationException(PROCESS_INTERRUPTED);
        }
        catch (ExecutionException | TimeoutException ignored) {
            throw new VoiceValidationException(PROCESS_UNAVAILABLE);
        }
    }

    private record StreamOutput(boolean hasBytes, String trailingLine) { }
}
