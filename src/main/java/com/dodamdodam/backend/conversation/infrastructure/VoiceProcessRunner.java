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
import java.util.function.Consumer;

/** 미디어 도구의 출력을 제한하고 기한 또는 취소 시 프로세스를 회수한다. */
final class VoiceProcessRunner {

    private static final int MAX_OUTPUT = 4 * 1024 * 1024;
    private static final int MAX_LINE = 1024;

    /** 고정 인자로 실행하며 stdout 소비자가 없으면 전체 출력을 제한된 크기로 읽어 버린다. */
    boolean run(List<String> command, long deadline, Consumer<String> stdout) {
        Process process = start(command, deadline);
        var output = new FutureTask<>(() -> readOutput(process.getInputStream(), stdout));
        var errors = new FutureTask<>(() -> readOutput(process.getErrorStream(), null));
        try {
            process.getOutputStream().close();
            Thread.startVirtualThread(output);
            Thread.startVirtualThread(errors);
            output.get(remaining(deadline), TimeUnit.NANOSECONDS);
            boolean hasError = errors.get(remaining(deadline), TimeUnit.NANOSECONDS);
            if (!process.waitFor(remaining(deadline), TimeUnit.NANOSECONDS)) {
                throw new VoiceValidationException(PROCESS_TIMEOUT);
            }
            return process.exitValue() == 0 && !hasError;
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

    /** stdout의 짧은 레코드만 전달하며 stderr 원문은 보관하지 않는다. */
    private boolean readOutput(InputStream stream, Consumer<String> consumer) throws IOException {
        try (var input = new BufferedInputStream(stream)) {
            byte[] line = consumer == null ? null : new byte[MAX_LINE];
            int length = 0;
            int total = 0;
            for (int value; (value = input.read()) != -1;) {
                if (++total > MAX_OUTPUT) {
                    throw new VoiceValidationException(PROCESS_OUTPUT_LIMIT);
                }
                if (line == null) {
                    continue;
                }
                if (value == '\n') {
                    consumer.accept(new String(line, 0, length, StandardCharsets.US_ASCII).strip());
                    length = 0;
                } else {
                    if (length == line.length) {
                        throw new VoiceValidationException(PROCESS_OUTPUT_LIMIT);
                    }
                    line[length++] = (byte) value;
                }
            }
            if (length > 0) {
                consumer.accept(new String(line, 0, length, StandardCharsets.US_ASCII).strip());
            }
            return total > 0;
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
}
