package com.dodamdodam.backend.conversation.infrastructure;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.when;

import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/** 실제 테스트 자식 프로세스를 프로브 또는 디코더 대신 실행해 종료 상태와 출력을 제어한다. */
public final class VoiceToolExitFixture {

    public enum Stage { PROBE, DECODE }

    public enum Output { NONE, RECORD, TRUNCATED }

    private final VoiceAudioValidator validator;
    private volatile boolean failed = true;

    public VoiceToolExitFixture(Path scratch, Stage faultStage, int exitCode, Output output) {
        var process = new VoiceProcessRunner();
        try (var runners = mockConstruction(VoiceProcessRunner.class, (runner, _) -> {
            when(runner.run(any(), anyLong(), anyInt(), any())).thenAnswer(invocation -> {
                List<String> command = invocation.getArgument(0);
                long deadline = invocation.getArgument(1);
                Consumer<String> stdout = invocation.getArgument(3);
                boolean probe = command.contains("-show_entries");
                var complete = probe ? "codec_name=opus|codec_type=audio\n" : "#tb 0: 1/48000\n0,0,0,960,0,0x00000000\n";
                if (!failed || faultStage != (probe ? Stage.PROBE : Stage.DECODE)) {
                    return process.run(child("exit", "0", complete, ""), deadline, 1, stdout);
                }
                var text = switch (output) {
                    case NONE -> "";
                    case RECORD -> complete;
                    case TRUNCATED -> complete + (probe ? "codec_na" : "0,");
                };
                return process.run(child("exit", Integer.toString(exitCode), text, ""), deadline, 1, stdout);
            });
        })) {
            validator = new VoiceAudioValidator(new VoiceValidationProperties("ffmpeg", "ffprobe", scratch, Duration.ofSeconds(5), 1));
        }
    }

    public void validate(byte[] bytes) {
        validator.validate(bytes);
    }

    public void recover() {
        failed = false;
    }

    static List<String> child(String... arguments) {
        var java = Path.of(System.getProperty("java.home"), "bin", "java");
        // Windows에서도 셸을 거치지 않고 같은 JVM을 직접 실행한다.
        if (System.getProperty("os.name").startsWith("Windows")) {
            java = java.resolveSibling("java.exe");
        }
        try {
            var classes = Path.of(Child.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            var command = new ArrayList<>(List.of(java.toString(), "-cp", classes.toString(), Child.class.getName()));
            command.addAll(List.of(arguments));
            return command;
        }
        catch (URISyntaxException failure) {
            throw new AssertionError(failure);
        }
    }

    public static final class Child {
        static void main(String[] args) throws Exception {
            switch (args[0]) {
                case "hang" -> {
                    System.out.println(ProcessHandle.current().pid());
                    Thread.sleep(30_000);
                }
                case "flood" -> System.out.print("sample-private-data".repeat(100_000));
                case "frames", "diagnostics" -> {
                    // 5 MiB를 짧은 줄로 보내 줄 길이와 전체 출력 한도를 구분한다.
                    var stream = args[0].equals("frames") ? System.out : System.err;
                    var block = ("0".repeat(511) + "\n").repeat(128).getBytes(java.nio.charset.StandardCharsets.US_ASCII);
                    for (int i = 0; i < 80; i++) {
                        stream.write(block);
                    }
                }
                case "version" -> {
                    System.out.println("test-tool version 1");
                    System.out.println("build options ".repeat(100));
                }
                case "stderr" -> {
                    System.err.print("sample-private-data".repeat(100_000));
                    System.out.println("public-result");
                }
                case "exit" -> {
                    if (!args[3].isEmpty()) {
                        Files.writeString(Path.of(args[3]), Long.toString(ProcessHandle.current().pid()));
                    }
                    System.out.print(args[2]);
                    System.exit(Integer.parseInt(args[1]));
                }
                default -> throw new IllegalArgumentException();
            }
        }
    }
}
