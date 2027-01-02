package com.dodamdodam.backend.conversation.api;

import com.dodamdodam.backend.TestcontainersConfiguration;
import com.dodamdodam.backend.auth.application.AuthRateLimitService;
import com.dodamdodam.backend.auth.exception.AuthRateLimitException;
import com.dodamdodam.backend.auth.session.AuthenticatedSession;
import com.dodamdodam.backend.auth.session.AuthenticatedSessionService;
import com.dodamdodam.backend.auth.session.SessionSecurityRepository;
import com.dodamdodam.backend.auth.session.TransactionalStoredSessionLookup;
import com.dodamdodam.backend.conversation.application.AiTurnContextService;
import com.dodamdodam.backend.conversation.application.AiTurnGateway;
import com.dodamdodam.backend.conversation.application.AllowedTextPolicy;
import com.dodamdodam.backend.conversation.application.TurnAcceptanceService;
import com.dodamdodam.backend.conversation.application.TurnResultService;
import com.dodamdodam.backend.conversation.application.VoiceTurnSubmissionService;
import com.dodamdodam.backend.conversation.domain.TextVisibility;
import com.dodamdodam.backend.conversation.dto.AiTurnMetadata;
import com.dodamdodam.backend.conversation.dto.AiTurnRequest;
import com.dodamdodam.backend.conversation.exception.ConversationException;
import com.dodamdodam.backend.conversation.exception.VoiceValidationException;
import com.dodamdodam.backend.conversation.infrastructure.ConversationRepository;
import com.dodamdodam.backend.conversation.infrastructure.ConversationTurnRepository;
import com.dodamdodam.backend.conversation.infrastructure.VoiceAudioValidator;
import com.dodamdodam.backend.conversation.infrastructure.VoiceDecoderCleanupFixture;
import com.dodamdodam.backend.conversation.infrastructure.VoiceDecoderCleanupFixture.DecodeOutcome;
import com.dodamdodam.backend.conversation.infrastructure.VoiceToolExitFixture;
import com.dodamdodam.backend.conversation.infrastructure.VoiceToolExitFixture.Output;
import com.dodamdodam.backend.conversation.infrastructure.VoiceToolExitFixture.Stage;
import com.dodamdodam.backend.conversation.infrastructure.VoiceUploadAdmission;
import jakarta.servlet.Filter;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.Part;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.Ordered;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockCookie;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.session.Session;
import org.springframework.session.jdbc.JdbcIndexedSessionRepository;
import org.springframework.session.web.http.CookieSerializer;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.support.StandardServletMultipartResolver;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"spring.session.jdbc.cleanup-cron=-", "app.conversation.turn.processing-timeout=20s",
                "app.conversation.voice-validation.max-concurrent=2"})
@Import({TestcontainersConfiguration.class, VoiceTurnPostTests.MultipartObservations.class})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Timeout(45)
class VoiceTurnPostTests {

    private static final OffsetDateTime NOW = OffsetDateTime.parse("2026-10-03T13:00:00.123456+09:00");
    private static final OffsetDateTime MIDNIGHT = OffsetDateTime.parse("2026-10-04T00:00:00+09:00");
    private static final String BOUNDARY = "scrum-87-test-boundary";
    private static final String VOICE_CONTENT_TYPE = "multipart/form-data; boundary=" + BOUNDARY;
    private static final String KEY_DISPOSITION = "form-data; name=\"clientRequestId\"";
    private static final String AUDIO_DISPOSITION = "form-data; name=\"audio\"; filename=\"test.webm\"";
    private static final String CONFLICTING_AUDIO_TYPES = "audio/webm\r\ncOnTeNt-TyPe: audio/ogg";
    private static final String UNCLOSED_PARAMETER = "; ext=\"x\\\"";
    private static final String THREE_BACKSLASHES = "; ext=\"x\\\\\\\"";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    private static byte[] audio;
    private static byte[] tooLongAudio;
    @TempDir static Path uploadRoot;

    @LocalServerPort private int port;
    @Autowired private JdbcTemplate jdbc;
    @MockitoSpyBean private JdbcIndexedSessionRepository sessions;
    @Autowired private TurnAcceptanceService acceptance;
    @MockitoSpyBean private TurnResultService results;
    @Autowired private VoiceTurnSubmissionService submissions;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private MultipartRequestProbe multipartRequests;
    @Autowired @Qualifier("cookieSerializer") private CookieSerializer cookies;
    @MockitoSpyBean private AuthRateLimitService rateLimits;
    @MockitoSpyBean private AuthenticatedSessionService authentication;
    @MockitoSpyBean private SessionSecurityRepository sessionSecurity;
    @MockitoSpyBean private ConversationRepository conversations;
    @MockitoSpyBean private ConversationTurnRepository turns;
    @MockitoSpyBean private VoiceAudioValidator validator;
    @MockitoSpyBean private AiTurnContextService context;
    @MockitoSpyBean private AiTurnGateway gateway;
    @MockitoSpyBean private TransactionalStoredSessionLookup storedSessions;
    @MockitoSpyBean private VoiceUploadAdmission uploads;
    @MockitoSpyBean(name = "multipartResolver") private StandardServletMultipartResolver multipartResolver;

    @DynamicPropertySource
    static void uploadDirectories(DynamicPropertyRegistry properties) throws IOException {
        var multipart = Files.createDirectories(uploadRoot.resolve("multipart"));
        var decoder = Files.createDirectories(uploadRoot.resolve("decoder"));
        properties.add("spring.servlet.multipart.location", multipart::toString);
        properties.add("app.conversation.voice-validation.temp-directory", decoder::toString);
    }

    @BeforeAll
    static void createAudio(@TempDir Path directory) throws Exception {
        audio = encodeWebm(directory.resolve("silent-fixture.webm"), "0.15");
        tooLongAudio = encodeWebm(directory.resolve("long-silent-fixture.webm"), "31");
    }

    private static byte[] encodeWebm(Path output, String duration, String... tracks) throws Exception {
        var ffmpeg = System.getenv().getOrDefault("VOICE_FFMPEG", "ffmpeg");
        var command = new ArrayList<>(List.of(ffmpeg, "-nostdin", "-loglevel", "error", "-f", "lavfi",
                "-i", "anullsrc=r=48000:cl=mono"));
        command.addAll(List.of(tracks));
        command.addAll(List.of("-t", duration, "-c:a", "libopus", "-live", "1", output.toString()));
        var encoder = new ProcessBuilder(command)
                .redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try {
            assertThat(encoder.waitFor(10, TimeUnit.SECONDS)).isTrue();
            assertThat(encoder.exitValue()).isZero();
            return Files.readAllBytes(output);
        }
        finally {
            encoder.destroyForcibly();
        }
    }

    @BeforeEach
    void setTime() {
        doReturn(NOW).when(conversations).currentTime();
        // 같은 주소의 이전 테스트가 소비한 전역 예산을 다음 테스트에 넘기지 않는다.
        jdbc.update("DELETE FROM auth_rate_limits WHERE action = 'API_IP'");
        multipartRequests.clear();
    }

    @Test
    void ignoresUnsupportedProfileWhenRejectingRetryingAndReplayingTheSameTurn() throws Exception {
        var fixture = fixture(true);
        var key = UUID.randomUUID();
        var token = csrf(fixture);
        var body = multipart(key, audio, "audio/webm", "");
        var profile = "application/json;profile=\"urn:example:v2\";q=1";
        var rejected = voiceUploadRequest(fixture, body, token, false)
                .header(HttpHeaders.ACCEPT, profile + ", application/json;q=0");
        var allowed = voiceUploadRequest(fixture, body, token, false)
                .header(HttpHeaders.ACCEPT, profile + ", application/json;q=0.5");
        var accesses = multipartRequests.watchRequest(fixture.path());

        assertThat(send(rejected).statusCode()).isEqualTo(406);
        assertThat(accesses.body().get()).isZero();
        assertThat(accesses.partsAndParameters().get()).isZero();
        assertThat(count(fixture)).isZero();
        verifyNoInteractions(validator, turns, context, gateway);
        verify(uploads, timeout(5000)).release();
        assertUploadFilesCleaned();

        var first = accepted(send(allowed), fixture, key);
        // 헤더를 여러 줄로 나눠도 기존 키의 응답을 거부하거나 재사용하는 기준은 같다.
        var split = voiceUploadRequest(fixture, body, token, true).header(HttpHeaders.ACCEPT, profile);
        assertThat(send(split.copy().header("accept", "application/json;q=0")).statusCode()).isEqualTo(406);
        assertThat(accepted(send(split.header("accept", "application/json;q=0.5")), fixture, key)).isEqualTo(first);
        assertThat(count(fixture)).isOne();
        verify(validator).validate(audio);
        verify(context).read(any());
        verify(gateway).request(any());
        verify(uploads, timeout(5000).times(4)).release();
        assertUploadFilesCleaned();
    }

    @ParameterizedTest
    @ValueSource(strings = {"application/json;charset=ISO-8859-1", "application/json;charset=UTF-16",
            "application/json;profile=\"urn:example:v2\""})
    void keepsJsonErrorsWhenOnlyTheFallbackRangeMatches(String preferred) throws Exception {
        var fixture = fixture(true);
        var token = csrf(fixture);
        var accept = preferred + ", application/json;q=0.5";
        var badKey = multipart("invalid", audio, "audio/webm", "");
        var badType = multipart(UUID.randomUUID(), audio, "audio/ogg", "");

        var validation = send(voiceUploadRequest(fixture, badKey, token, false).header(HttpHeaders.ACCEPT, accept));
        var unsupported = send(voiceUploadRequest(fixture, badType, token, false).header(HttpHeaders.ACCEPT, accept));

        error(validation, 400, "VALIDATION_FAILED");
        error(unsupported, 415, "AUDIO_FORMAT_UNSUPPORTED");
        for (var response : List.of(validation, unsupported)) {
            var type = MediaType.parseMediaType(response.headers().firstValue(HttpHeaders.CONTENT_TYPE).orElseThrow());
            assertThat(type.equalsTypeAndSubtype(MediaType.APPLICATION_JSON)).isTrue();
            assertThat(type.getParameters().keySet()).isSubsetOf("charset");
            assertThat(type.getCharset()).isIn(null, StandardCharsets.UTF_8);
        }
        assertThat(count(fixture)).isZero();
        verifyNoInteractions(context, gateway);
    }

    @ParameterizedTest
    @ValueSource(strings = {"audio/wav", "application/xml", "text/plain", "application/json;q=0",
            "application/json;profile=\"urn:example:v2\"", "application/json;q=1;version=2, application/json;q=0",
            "application/json;charset=UTF-8;profile=v1, application/json;q=0",
            "application/json;charset='UTF-8';q=1, application/json;q=0",
            "application/json;q =1", "application/json;q= 1", "application/json; q = 1", "application/json;q\t=\t1",
            "application/json; charset = UTF-8;q=1, application/json;q=0", "text/plain;profile = v1, application/json",
            "application/json;charset=\"UTF\\-8\";q=0, */*",
            "application/*;level=1, */*;q=0", "*/*;version=2", "application/*+json, application/*;q=0",
            "", ", ,", "*", "*;q=1", "text/plain, *, application/json",
            "application/json;q=1e0", "application/json;q=0.0001", "application/json;q=0;q=1",
            "application/json;q=0, */*;q=0.5", "application/*;q=0, */*;q=0.5", "application/*+json;q=0",
            "application/json;charset=ISO-8859-1", "application/json;charset=UTF-8;q=0, application/json"})
    void rejectsUnacceptableResponseBeforeAcceptingTurn(String accept) throws Exception {
        var fixture = fixture(true);
        var key = UUID.randomUUID();
        var token = csrf(fixture);
        var body = multipart(key, audio, "audio/webm", "");
        var response = send(voiceUploadRequest(fixture, body, token, false).header(HttpHeaders.ACCEPT, accept));

        // 406을 반환한 요청은 발화를 남기거나 재시도에서 기존 키로 취급되면 안 된다.
        assertThat(response.statusCode()).as("Accept=%s", accept).isEqualTo(406);
        assertThat(response.body()).isEmpty();
        assertThat(response.headers().firstValue(HttpHeaders.CACHE_CONTROL)).hasValue("no-store");
        assertThat(response.headers().firstValue("X-Request-ID")).isPresent();
        assertThat(count(fixture)).isZero();
        verifyNoInteractions(validator, turns, context, gateway);
        assertUploadFilesCleaned();
        accepted(post(fixture, key, audio), fixture, key);
        verify(gateway).request(any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"application/json", "*/*", "application/*", "application/json;q=0.5, */*;q=0",
            "application/json;profile=\"a,b\";q=0, */*;q=0.1",
            "application/json;profile=\"a,*,b\";q=0, */*;q=0.1",
            "application/json;profile=\"x\\\"; q = 0\";q=0, application/json; q=1",
            "application/json;charset=UTF-8;v=2;q=0, application/json;q=0.5",
            "application/json;CHARSET=\"utf-8\";Q=0.001, application/json;q=0",
            "application/json;charset='UTF-8';q=0, */*",
            "application/json;charset=\"UTF\\-8\";q=1, application/json;q=0",
            "application/json;q=0, application/*+json;q=0, application/json;charset=UTF-8;q=1.000",
            "application/json;charset=UTF-8", "application/json;charset=ISO-8859-1, application/json;q=0.5",
            "application/json;charset=ISO-8859-1;q=0, application/json",
            "text/plain;charset=ISO-8859-10, application/json", "application/json;charset=UTF-7, application/json;q=0.5",
            "application/json;charset=\"UTF\\-7\", application/json;q=0.5", "text/plain;charset=not!known, application/json"})
    void acceptsCompatibleJsonResponse(String accept) throws Exception {
        var fixture = fixture(true);
        var key = UUID.randomUUID();
        var token = csrf(fixture);
        var body = multipart(key, audio, "audio/webm", "");
        var response = send(voiceUploadRequest(fixture, body, token, false).header(HttpHeaders.ACCEPT, accept));

        accepted(response, fixture, key);
        verify(gateway).request(any());
    }

    @Test
    void preservesRootPaddingInRequestHashAndGatewayAudio() throws Exception {
        var fixture = fixture(true);
        var key = UUID.randomUUID();
        // 이 테스트의 FFmpeg WebM 헤더는 크기를 한 바이트로 표시한다.
        int segment = 5 + (audio[4] & 0x7f);
        assertThat(ByteBuffer.wrap(audio).getInt(segment)).isEqualTo(0x18538067);
        var padded = ByteBuffer.allocate(audio.length + 3).put(audio, 0, segment)
                .put(new byte[] {(byte) 0xec, (byte) 0x81, 0}).put(audio, segment, audio.length - segment).array();
        doAnswer(invocation -> {
            AiTurnRequest request = invocation.getArgument(0);
            var file = (ByteArrayResource) request.multipartBody().getFirst("audio").getBody();
            assertThat(file.getByteArray()).isEqualTo(padded);
            return invocation.callRealMethod();
        }).when(gateway).request(any());

        var first = accepted(post(fixture, key, padded), fixture, key);
        assertThat(accepted(post(fixture, key, padded), fixture, key)).isEqualTo(first);
        error(post(fixture, key, audio), 409, "IDEMPOTENCY_CONFLICT");
        verify(gateway).request(any());
        verify(validator).validate(any(byte[].class));
    }

    @ParameterizedTest
    @ValueSource(strings = {CONFLICTING_AUDIO_TYPES, "audio/webm" + UNCLOSED_PARAMETER, "audio/webm; codecs=vorbis"})
    void realUploadCommitsBeforeMockAndReplaysBeforeDecoding(String invalidType) throws Exception {
        var fixture = fixture(true);
        var key = UUID.randomUUID();
        var gatewayTransactionState = new AtomicReference<List<Boolean>>();
        doAnswer(invocation -> {
            // 기한 검사에서 실제 JDBC 연결을 획득한 뒤 기존 고정 시각을 반환한다.
            assertThat(invocation.callRealMethod()).isNotNull();
            return NOW;
        }).when(conversations).currentTime();
        doAnswer(invocation -> {
            gatewayTransactionState.set(List.of(TransactionSynchronizationManager.isActualTransactionActive(),
                    TransactionSynchronizationManager.isSynchronizationActive(),
                    TransactionSynchronizationManager.hasResource(jdbc.getDataSource())));
            AiTurnRequest request = invocation.getArgument(0);
            assertThat(request.metadata().child().nickname()).isEqualTo("별이");
            assertThat(request.metadata().conversationId()).isEqualTo(fixture.conversationId());
            assertThat(request.metadata().requestId()).isNotEqualTo(key);
            assertThat(request.metadata().turnId()).isEqualTo(turnId(fixture));
            assertThat(OffsetDateTime.parse(request.metadata().deadline())).isEqualTo(NOW.plusSeconds(20));
            assertThat(state(fixture)).isEqualTo("PROCESSING");
            return invocation.callRealMethod();
        }).when(gateway).request(any());

        var first = accepted(post(fixture, key, audio), fixture, key);
        assertThat(gatewayTransactionState.get()).as("게이트웨이 진입 시 실제 트랜잭션, 동기화, JDBC 연결")
                .containsExactly(false, false, false);
        doReturn(NOW.plusSeconds(4)).when(conversations).currentTime();
        var token = csrf(fixture);
        var replayBody = multipart(key, audio, invalidType, "");
        var retry = send(fixture, replayBody, token, true);
        assertThat(accepted(retry, fixture, key)).isEqualTo(first);
        error(send(fixture, multipart(key, new byte[] {1, 2, 3}, invalidType, ""), token, true),
                409, "IDEMPOTENCY_CONFLICT");
        error(send(fixture, multipart(UUID.randomUUID(), audio, invalidType, ""), token, true),
                409, "TURN_IN_PROGRESS");

        assertThat(deadline(fixture)).isEqualTo(NOW.plusSeconds(20));
        assertThat(state(fixture)).isEqualTo("PROCESSING");

        doReturn(NOW.plusSeconds(20)).when(conversations).currentTime();
        var expiredReplay = send(fixture, replayBody, token, true);
        assertThat(expiredReplay.statusCode()).isEqualTo(200);
        var expiredTurn = JSON.readTree(expiredReplay.body()).path("data").path("turn");
        assertThat(expiredTurn.path("errorCode").stringValue()).isEqualTo("AI_TIMEOUT");
        assertThat(expiredTurn.path("turnId").stringValue()).isEqualTo(first.path("turnId").stringValue());
        assertThat(deadline(fixture)).isEqualTo(NOW.plusSeconds(20));
        assertThat(count(fixture)).isOne();
        verify(validator).validate(any(byte[].class));
        verify(context).read(any());
        verify(gateway).request(any());
    }

    @ParameterizedTest
    @CsvSource({"corrupt, 415, AUDIO_FORMAT_UNSUPPORTED", "mime, 415, AUDIO_FORMAT_UNSUPPORTED", "duration, 400, VALIDATION_FAILED"})
    void checksProcessingConflictBeforeValidatingAudioForANewKey(String invalidInput, int idleStatus, String idleCode) throws Exception {
        var busy = fixture(true);
        var idle = fixture(true);
        var firstKey = UUID.randomUUID();
        var first = accepted(post(busy, firstKey, audio), busy, firstKey);
        var firstDeadline = deadline(busy);

        var invalidAudio = switch (invalidInput) {
            case "corrupt" -> Arrays.copyOf(audio, audio.length - 4);
            case "mime" -> audio;
            case "duration" -> tooLongAudio;
            default -> throw new IllegalArgumentException(invalidInput);
        };
        var invalidMime = "mime".equals(invalidInput);
        var body = multipart(UUID.randomUUID(), invalidAudio, invalidMime ? "audio/ogg" : "audio/webm", "");

        error(send(busy, body, csrf(busy), true), 409, "TURN_IN_PROGRESS");

        assertThat(count(busy)).isEqualTo(1);
        assertThat(turnId(busy)).hasToString(first.path("turnId").stringValue());
        assertThat(deadline(busy)).isEqualTo(firstDeadline);
        assertThat(state(busy)).isEqualTo("PROCESSING");
        verify(validator).validate(any(byte[].class));
        verify(context).read(any());
        verify(gateway).request(any());

        var rejected = send(idle, body, csrf(idle), true);
        error(rejected, idleStatus, idleCode);
        if (idleStatus == 400) {
            assertThat(JSON.readTree(rejected.body()).path("error").path("fields").path(0).path("field").stringValue())
                    .isEqualTo("audio");
        }
        assertThat(count(idle)).isZero();
        verify(validator, times(invalidMime ? 1 : 2)).validate(any(byte[].class));
        verify(context).read(any());
        verify(gateway).request(any());
    }

    @Test
    void rejectsSubmissionInsideExistingTransactionBeforeAcceptanceOrDispatch() {
        var fixture = fixture(true);
        var contextId = jdbc.queryForObject("SELECT id FROM session_security WHERE account_id = ?", UUID.class, fixture.accountId());
        var session = new AuthenticatedSession(fixture.accountId(), contextId);
        var transaction = new TransactionTemplate(transactions);

        assertThatThrownBy(() -> transaction.execute(_ -> submissions.submit(session, fixture.sessionId(), fixture.childId(),
                fixture.conversationId(), UUID.randomUUID(), audio, () -> validator.validate(audio))))
                .isInstanceOf(IllegalTransactionStateException.class);
        assertThatThrownBy(() -> transaction.execute(_ -> acceptance.verifyResponse(session, fixture.sessionId(),
                fixture.childId(), fixture.conversationId(), UUID.randomUUID())))
                .isInstanceOf(IllegalTransactionStateException.class);

        assertThat(count(fixture)).isZero();
        verifyNoInteractions(validator, turns, context, gateway);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void checksTenMebibyteFileLimitAtTheMultipartAndDecoderBoundary(boolean chunked) throws Exception {
        var fixture = fixture(true);
        var key = UUID.randomUUID();
        var csrf = csrf(fixture);
        var overLimit = multipart(key, new byte[VoiceAudioValidator.MAX_BYTES + 1], "audio/webm", "");
        var atLimit = multipart(key, paddedAudio(VoiceAudioValidator.MAX_BYTES), "audio/webm", "");

        error(sendVoiceUpload(fixture, overLimit, csrf, chunked), 413, "AUDIO_TOO_LARGE");
        verify(uploads, timeout(5000)).release();
        assertUploadFilesCleaned();
        assertThat(count(fixture)).isZero();
        verifyNoInteractions(validator, context, gateway);

        accepted(sendVoiceUpload(fixture, atLimit, csrf, chunked), fixture, key);

        verify(uploads, timeout(5000).times(2)).release();
        assertUploadFilesCleaned();
        assertThat(state(fixture)).isEqualTo("PROCESSING");
        verify(gateway).request(any());
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void contextFailureReturns502AndKeepsTerminalReplayWithoutCallingMock(CapturedOutput output) throws Exception {
        var fixture = fixture(true);
        var key = UUID.randomUUID();
        var detail = "문맥 조회 시험용 내부 값";
        doThrow(new DataAccessResourceFailureException(detail)).when(context).read(any());

        var response = post(fixture, key, audio);
        error(response, 502, "AI_UPSTREAM_FAILED");
        assertThat(response.body()).doesNotContain(detail);
        assertThat(output.getAll()).contains("발화 AI 문맥 조회 실패").doesNotContain(detail, "발화 AI 서버 응답 실패", "발화 AI 서버 호출 실패");
        assertThat(state(fixture)).isEqualTo("FAILED");
        assertThat(turnError(fixture)).isEqualTo("AI_UPSTREAM_FAILED");
        var replay = post(fixture, key, audio);
        assertThat(replay.statusCode()).isEqualTo(200);
        var data = JSON.readTree(replay.body()).path("data");
        assertThat(data.path("turn").path("turnId").stringValue()).isEqualTo(turnId(fixture).toString());
        assertThat(data.path("turn").path("errorCode").stringValue()).isEqualTo("AI_UPSTREAM_FAILED");
        assertThat(data.path("audio").isNull()).isTrue();
        assertThat(data.path("topicSuggestions").size()).isZero();
        verify(validator).validate(audio);
        verifyNoInteractions(gateway);
    }

    @ParameterizedTest
    @CsvSource({"-1000, 502, AI_UPSTREAM_FAILED", "0, 504, AI_TIMEOUT"})
    void preAiClockFailureSettlesOnceWithOriginalDeadline(long recoveryOffsetNanos, int status, String code) throws Exception {
        var fixture = fixture(true);
        var key = UUID.randomUUID();
        var originalDeadline = NOW.plusSeconds(20);
        var originalTurn = new AtomicReference<UUID>();
        afterContextRead(metadata -> {
            if (originalTurn.compareAndSet(null, metadata.turnId())) {
                doThrow(clockReadFailure()).doReturn(originalDeadline.plusNanos(recoveryOffsetNanos))
                        .when(conversations).currentTime();
            }
        });

        error(post(fixture, key, audio), status, code);
        assertThat(turnId(fixture)).isEqualTo(originalTurn.get());
        assertThat(deadline(fixture)).isEqualTo(originalDeadline);
        assertThat(state(fixture)).isEqualTo("FAILED");
        assertThat(turnError(fixture)).isEqualTo(code);
        verify(results).fail(any(), anyString(), any(), any());
        verifyNoMoreInteractions(results);
        verifyNoInteractions(gateway);

        var replay = post(fixture, key, audio);
        assertThat(replay.statusCode()).isEqualTo(200);
        var replayed = JSON.readTree(replay.body()).path("data").path("turn");
        assertThat(replayed.path("turnId").stringValue()).isEqualTo(originalTurn.get().toString());
        assertThat(replayed.path("status").stringValue()).isEqualTo("FAILED");
        assertThat(replayed.path("errorCode").stringValue()).isEqualTo(code);
        assertThat(deadline(fixture)).isEqualTo(originalDeadline);
        verifyNoInteractions(gateway);

        var newKey = UUID.randomUUID();
        var next = post(fixture, newKey, audio);
        assertThat(next.statusCode()).as(next.body()).isEqualTo(202);
        var data = JSON.readTree(next.body()).path("data");
        assertThat(data.path("clientRequestId").stringValue()).isEqualTo(newKey.toString());
        assertThat(data.path("turnId").stringValue()).isNotEqualTo(originalTurn.get().toString());
        assertThat(data.path("status").stringValue()).isEqualTo("PROCESSING");
        assertThat(count(fixture)).isEqualTo(2);
        verify(gateway).request(any());
        verifyNoMoreInteractions(results);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void preAiSettlementDatabaseFailurePropagatesOnce(boolean overdue) throws Exception {
        var fixture = fixture(true);
        var originalDeadline = NOW.plusSeconds(20);
        afterContextRead(_ -> {
            if (overdue) {
                doReturn(originalDeadline).doThrow(clockReadFailure()).doReturn(originalDeadline)
                        .when(conversations).currentTime();
            } else {
                doThrow(clockReadFailure(), clockReadFailure()).doReturn(NOW).when(conversations).currentTime();
            }
        });

        error(post(fixture, UUID.randomUUID(), audio), 500, "INTERNAL_ERROR");
        assertThat(count(fixture)).isOne();
        assertThat(state(fixture)).isEqualTo("PROCESSING");
        assertThat(turnError(fixture)).isNull();
        assertThat(deadline(fixture)).isEqualTo(originalDeadline);
        verifyNoInteractions(gateway);
        if (overdue) {
            verify(results).expireOverdue(fixture.accountId(), fixture.childId(), fixture.conversationId());
        } else {
            verify(results).fail(any(), anyString(), any(), any());
        }
        verifyNoMoreInteractions(results);
    }

    @Test
    void postAiClockFailureDoesNotRecordUpstreamFailure() throws Exception {
        var fixture = fixture(true);
        doAnswer(invocation -> {
            var response = (ResponseEntity<?>) invocation.callRealMethod();
            assertThat(response.getStatusCode().is2xxSuccessful()).isTrue();
            doThrow(clockReadFailure()).doReturn(NOW).when(conversations).currentTime();
            return response;
        }).when(gateway).request(any());

        error(post(fixture, UUID.randomUUID(), audio), 500, "INTERNAL_ERROR");
        assertThat(count(fixture)).isOne();
        assertThat(state(fixture)).isEqualTo("PROCESSING");
        assertThat(turnError(fixture)).isNull();
        assertThat(deadline(fixture)).isEqualTo(NOW.plusSeconds(20));
        verify(gateway).request(any());
        verifyNoInteractions(results);
    }

    private void afterContextRead(Consumer<AiTurnMetadata> afterRead) {
        doAnswer(invocation -> {
            var metadata = (AiTurnMetadata) invocation.callRealMethod();
            afterRead.accept(metadata);
            return metadata;
        }).when(AopTestUtils.<AiTurnContextService>getUltimateTargetObject(context)).read(any());
    }

    private static ConversationException clockReadFailure() {
        return new ConversationException(new DataAccessResourceFailureException("DB 시각 조회 시험용 오류"));
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void mockTokenRejectionUsesExistingPublicError(CapturedOutput output) throws Exception {
        var fixture = fixture(true);
        doReturn(ResponseEntity.status(413).contentType(MediaType.APPLICATION_JSON)
                .body("{\"error\":{\"stage\":\"REQUEST\",\"code\":\"CONTEXT_TOO_LARGE\"}}".getBytes(StandardCharsets.UTF_8)))
                .when(gateway).request(any());

        var response = post(fixture, UUID.randomUUID(), audio);
        error(response, 502, "AI_UPSTREAM_FAILED");
        assertThat(response.body()).doesNotContain("CONTEXT_TOO_LARGE");
        assertThat(output.getAll()).contains("발화 AI 서버 응답 실패 (HTTP 413)").doesNotContain("발화 AI 문맥 조회 실패");
        assertThat(state(fixture)).isEqualTo("FAILED");
        assertThat(turnError(fixture)).isEqualTo("AI_UPSTREAM_FAILED");
        verify(gateway).request(any());
    }

    @Test
    void expireOverdueCanFinishTheCommittedTurnWhileMockIsWaiting() throws Exception {
        var fixture = fixture(true);
        var key = UUID.randomUUID();
        var clock = new AtomicReference<>(NOW);
        var dispatched = new CountDownLatch(1);
        var resumeMock = new CountDownLatch(1);
        var processingDeadline = NOW.plusSeconds(20);
        doAnswer(_ -> clock.get()).when(conversations).currentTime();
        doAnswer(invocation -> {
            dispatched.countDown();
            assertThat(resumeMock.await(15, TimeUnit.SECONDS)).isTrue();
            return invocation.callRealMethod();
        }).when(gateway).request(any());

        try (var worker = Executors.newVirtualThreadPerTaskExecutor()) {
            var pending = worker.submit(() -> post(fixture, key, audio));
            try {
                assertThat(dispatched.await(10, TimeUnit.SECONDS)).isTrue();
                assertThat(state(fixture)).isEqualTo("PROCESSING");
                clock.set(processingDeadline.minusNanos(1_000));
                assertThat(results.expireOverdue(fixture.accountId(), fixture.childId(), fixture.conversationId()).expired()).isZero();
                clock.set(processingDeadline);
                assertThat(results.expireOverdue(fixture.accountId(), fixture.childId(), fixture.conversationId()).expired()).isEqualTo(1);
                assertThat(state(fixture)).isEqualTo("FAILED");
                assertThat(turnError(fixture)).isEqualTo("AI_TIMEOUT");
                clock.set(processingDeadline.plusSeconds(1));
            }
            finally {
                resumeMock.countDown();
            }
            error(pending.get(10, TimeUnit.SECONDS), 504, "AI_TIMEOUT");
        }
        assertThat(results.expireOverdue(fixture.accountId(), fixture.childId(), fixture.conversationId()).expired()).isZero();
        assertThat(deadline(fixture)).isEqualTo(processingDeadline);
        assertThat(jdbc.queryForObject("SELECT completed_at FROM conversation_turns WHERE id = ?", OffsetDateTime.class, turnId(fixture)))
                .isEqualTo(processingDeadline);
        var retry = post(fixture, key, audio);
        assertThat(retry.statusCode()).isEqualTo(200);
        var turn = JSON.readTree(retry.body()).path("data").path("turn");
        assertThat(turn.path("status").stringValue()).isEqualTo("FAILED");
        assertThat(turn.path("errorCode").stringValue()).isEqualTo("AI_TIMEOUT");
        assertThat(turn.path("childText").isNull()).isTrue();
        assertThat(turn.path("replyText").isNull()).isTrue();
        verify(gateway).request(any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void deadlineEqualityBeforeOrDuringAiExpiresWithoutRenewal(boolean duringAi) throws Exception {
        var fixture = fixture(true);
        if (duringAi) {
            doAnswer(invocation -> {
                doReturn(NOW.plusSeconds(20)).when(conversations).currentTime();
                return invocation.callRealMethod();
            }).when(gateway).request(any());
        } else {
            doAnswer(invocation -> {
                var metadata = invocation.callRealMethod();
                doReturn(NOW.plusSeconds(20)).when(conversations).currentTime();
                return metadata;
            }).when(AopTestUtils.<AiTurnContextService>getUltimateTargetObject(context)).read(any());
        }

        error(post(fixture, UUID.randomUUID(), audio), 504, "AI_TIMEOUT");
        assertThat(state(fixture)).isEqualTo("FAILED");
        assertThat(turnError(fixture)).isEqualTo("AI_TIMEOUT");
        assertThat(deadline(fixture)).isEqualTo(NOW.plusSeconds(20));
        if (duringAi) {
            verify(gateway).request(any());
        } else {
            verifyNoInteractions(gateway);
        }
    }

    @Test
    void commitFailureDoesNotReadContextOrRequestAi() throws Exception {
        var fixture = fixture(true);
        var repository = AopTestUtils.<ConversationTurnRepository>getUltimateTargetObject(turns);
        doAnswer(invocation -> {
            var result = invocation.callRealMethod();
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void beforeCommit(boolean readOnly) {
                    throw new DataAccessResourceFailureException("접수 커밋 실패 시험용 오류");
                }
            });
            return result;
        }).when(repository).insertProcessing(any(), any(), any(), anyString(), anyInt(), any(), any());

        error(post(fixture, UUID.randomUUID(), audio), 500, "INTERNAL_ERROR");
        assertThat(count(fixture)).isZero();
        verifyNoInteractions(context, gateway);
        assertUploadFilesCleaned();
        verify(uploads, timeout(5000)).release();
    }

    @Test
    void holdsJdbcSessionLockUntilNewTurnAcceptanceCommits() throws Exception {
        var fixture = fixture(true);
        var probe = new TransactionTemplate(transactions);
        probe.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        var lockState = new AtomicReference<String>();
        var repository = AopTestUtils.<ConversationTurnRepository>getUltimateTargetObject(turns);
        doAnswer(invocation -> {
            var inserted = invocation.callRealMethod();
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void beforeCommit(boolean readOnly) {
                    // 데이터를 변경하지 않고 삭제와 충돌하는 행 잠금이 남아 있는지 검사한다.
                    try {
                        probe.executeWithoutResult(_ -> jdbc.queryForObject("""
                                SELECT SESSION_ID FROM SPRING_SESSION WHERE SESSION_ID = ? FOR UPDATE NOWAIT
                                """, String.class, fixture.sessionId()));
                        lockState.set("lock acquired");
                    }
                    catch (DataAccessException failure) {
                        if (failure.getMostSpecificCause() instanceof SQLException sqlFailure) {
                            lockState.set(sqlFailure.getSQLState());
                        }
                        else {
                            throw failure;
                        }
                    }
                }
            });
            return inserted;
        }).when(repository).insertProcessing(any(), any(), any(), anyString(), anyInt(), any(), any());

        var key = UUID.randomUUID();
        accepted(post(fixture, key, audio), fixture, key);

        assertThat(lockState.get()).isEqualTo("55P03");
        verify(gateway).request(any());
    }

    @Test
    void uploadSlotsCoverDatabaseWaitMockAndServletCleanup() throws Exception {
        var first = fixture(true);
        var second = fixture(true);
        var rejected = fixture(true);
        var firstKey = UUID.randomUUID();
        var secondKey = UUID.randomUUID();
        var rejectedKey = UUID.randomUUID();
        var firstCsrf = csrf(first);
        var secondCsrf = csrf(second);
        var rejectedCsrf = csrf(rejected);
        var firstParts = multipartRequests.watch(first.path());
        var rejectedParts = multipartRequests.watch(rejected.path());

        var dbLocked = new CountDownLatch(1);
        var releaseDb = new CountDownLatch(1);
        var reachedPrecheck = new CountDownLatch(2);
        var enteredMock = new CountDownLatch(2);
        var releaseMock = new CountDownLatch(1);
        var reachedCleanup = new CountDownLatch(2);
        var releaseCleanup = new CountDownLatch(1);
        var blocker = new AtomicInteger();
        var waiters = new ConcurrentLinkedQueue<Integer>();

        doAnswer(invocation -> {
            waiters.add(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
            reachedPrecheck.countDown();
            return invocation.callRealMethod();
        }).when(AopTestUtils.<ConversationRepository>getUltimateTargetObject(conversations)).findForUpdate(any(), any());
        doAnswer(invocation -> {
            enteredMock.countDown();
            awaitStage(releaseMock);
            return invocation.callRealMethod();
        }).when(gateway).request(any());
        doAnswer(invocation -> {
            reachedCleanup.countDown();
            awaitStage(releaseCleanup);
            return invocation.callRealMethod();
        }).when(multipartResolver).cleanupMultipart(any());

        try (var worker = Executors.newVirtualThreadPerTaskExecutor()) {
            var lock = worker.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(_ -> {
                jdbc.queryForList("SELECT id FROM conversations WHERE id IN (?, ?) ORDER BY id FOR UPDATE",
                        first.conversationId(), second.conversationId());
                blocker.set(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                dbLocked.countDown();
                awaitStage(releaseDb);
            }));
            try {
                awaitStage(dbLocked);
                var one = worker.submit(() -> send(first, multipart(firstKey, audio, "audio/webm", ""), firstCsrf, true));
                var two = worker.submit(() -> send(second, multipart(secondKey, audio, "audio/webm", ""), secondCsrf, true));

                awaitStage(reachedPrecheck);
                assertThat(waiters).hasSize(2);
                assertDatabaseWaiters(waiters, blocker.get());
                assertThat(firstParts.get()).isPositive();
                assertThat(uploadRoot.resolve("multipart")).isNotEmptyDirectory();
                assertSaturated(rejected, rejectedKey, rejectedCsrf, rejectedParts);
                verify(validator, times(2)).readBounded(any());
                verify(validator, never()).validate(any(byte[].class));
                verifyNoInteractions(context, gateway);

                releaseDb.countDown();
                lock.get(5, TimeUnit.SECONDS);
                awaitStage(enteredMock);
                assertSaturated(rejected, rejectedKey, rejectedCsrf, rejectedParts);
                assertThat(uploadRoot.resolve("multipart")).isNotEmptyDirectory();
                assertThat(uploadRoot.resolve("decoder")).isEmptyDirectory();

                releaseMock.countDown();
                awaitStage(reachedCleanup);
                assertSaturated(rejected, rejectedKey, rejectedCsrf, rejectedParts);
                assertThat(uploadRoot.resolve("multipart")).isNotEmptyDirectory();
                verify(uploads, never()).release();

                releaseCleanup.countDown();
                accepted(one.get(5, TimeUnit.SECONDS), first, firstKey);
                accepted(two.get(5, TimeUnit.SECONDS), second, secondKey);
            }
            finally {
                releaseDb.countDown();
                releaseMock.countDown();
                releaseCleanup.countDown();
            }
        }
        assertUploadFilesCleaned();
        verify(uploads, timeout(5000).times(2)).release();
        verify(gateway, times(2)).request(any());

        accepted(post(rejected, rejectedKey, audio), rejected, rejectedKey);
        verify(uploads, timeout(5000).times(3)).release();
        assertUploadFilesCleaned();
    }

    @ParameterizedTest
    @ValueSource(ints = {3, 10})
    void returnsCommonErrorForLargeUploadsWhenSlotsAreFull(int sizeMebibytes) throws Exception {
        var fixture = fixture(true);
        var token = csrf(fixture);
        var parts = multipartRequests.watch(fixture.path());
        var body = multipart(UUID.randomUUID(), paddedAudio(sizeMebibytes * 1024 * 1024), "audio/webm", "");
        doThrow(new VoiceValidationException(VoiceValidationException.Reason.PROCESS_BUSY)).when(uploads).acquire();

        // 일반 고정 길이 HTTP 전송으로 서버가 본문을 읽기 전에 거부하는 경로를 검증한다.
        var connection = (HttpURLConnection) uri(fixture.path()).toURL().openConnection();
        connection.setConnectTimeout(5_000);
        connection.setReadTimeout(5_000);
        connection.setRequestMethod("POST");
        connection.setRequestProperty("Cookie", fixture.cookie() + "; XSRF-TOKEN=" + token);
        connection.setRequestProperty("X-XSRF-TOKEN", token);
        connection.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + BOUNDARY);
        connection.setFixedLengthStreamingMode(body.length);
        connection.setDoOutput(true);
        try {
            try (var output = connection.getOutputStream()) {
                output.write(body);
            }
            assertThat(connection.getResponseCode()).isEqualTo(500);
            assertThat(connection.getContentType()).startsWith(MediaType.APPLICATION_JSON_VALUE);
            try (var input = connection.getErrorStream()) {
                assertThat(input).isNotNull();
                assertSaturationError(JSON.readTree(input), connection.getHeaderField("X-Request-ID"));
            }
        }
        finally {
            connection.disconnect();
        }

        assertThat(parts.get()).isZero();
        assertThat(count(fixture)).isZero();
        assertUploadFilesCleaned();
        verify(uploads).acquire();
        verify(uploads, never()).release();
        verifyNoInteractions(validator, context, gateway);
    }

    @Test
    void authenticationAndCsrfRejectBeforeMultipartAccessOrSlotAcquisition() throws Exception {
        var fixture = fixture(true);
        var token = csrf(fixture);
        var accesses = multipartRequests.watchRequest(fixture.path());
        var anonymous = new Fixture(fixture.accountId(), fixture.childId(), fixture.conversationId(), "", "unrelated=1");
        var body = multipart(UUID.randomUUID(), audio, "audio/webm", "");

        error(send(anonymous, body, token, true), 401, "AUTHENTICATION_REQUIRED");
        error(send(fixture, body, token, false), 403, "CSRF_INVALID");

        // 응답 형식을 제공할 수 없어도 인증·CSRF 오류가 우선한다.
        var accept = "application/json;profile=v2";
        error(send(voiceUploadRequest(anonymous, body, token, false).header(HttpHeaders.ACCEPT, accept)),
                401, "AUTHENTICATION_REQUIRED");
        error(send(multipartRequest(fixture.path(), "POST", body, false)
                .header(HttpHeaders.COOKIE, fixture.cookie() + "; XSRF-TOKEN=" + token)
                .header(HttpHeaders.ACCEPT, accept)), 403, "CSRF_INVALID");

        assertVoiceUploadUnread(fixture, accesses);
    }

    @Test
    void globalRateLimitPrecedesContentTypeAndCsrf() throws Exception {
        var fixture = fixture(true);
        var token = csrf(fixture);
        var parts = multipartRequests.watch(fixture.path());
        // 전역 예산이 소진된 요청에는 형식 검사보다 429와 재시도 안내를 먼저 반환한다.
        doThrow(new AuthRateLimitException(30)).when(rateLimits).reserve(any());

        var response = send(fixture, "{}".getBytes(StandardCharsets.UTF_8), token, false, MediaType.APPLICATION_JSON_VALUE);

        error(response, 429, "RATE_LIMITED");
        assertThat(response.headers().firstValue("Retry-After")).contains("30");
        assertThat(parts.get()).isZero();
        verifyNoInteractions(uploads, validator, context, gateway);
        assertThat(count(fixture)).isZero();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            VOICE_CONTENT_TYPE + "|application/json", "application/json|" + VOICE_CONTENT_TYPE,
            VOICE_CONTENT_TYPE + "|multipart/form-data; boundary=other-boundary",
            "multipart/form-data; boundary=other-boundary|" + VOICE_CONTENT_TYPE,
            VOICE_CONTENT_TYPE + "|" + VOICE_CONTENT_TYPE
    })
    void rejectsRepeatedVoiceContentTypeBeforeReadingUpload(String firstType, String secondType) throws Exception {
        var fixture = fixture(true);
        var key = UUID.randomUUID();
        var token = csrf(fixture);
        var body = multipart(key, audio, "audio/webm", "");
        var accesses = multipartRequests.watchRequest(fixture.path());
        var request = duplicateContentTypeRequest(fixture, body, firstType, secondType)
                .header(HttpHeaders.COOKIE, fixture.cookie() + "; XSRF-TOKEN=" + token).header("X-XSRF-TOKEN", token);

        assertVoiceHeaderRejected(send(request), fixture, accesses);

        assertVoiceUploadAcceptedAndReplayed(fixture, key, token, body, 2);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {
            VOICE_CONTENT_TYPE + UNCLOSED_PARAMETER, VOICE_CONTENT_TYPE + THREE_BACKSLASHES,
            VOICE_CONTENT_TYPE + "; ext='a/b'", "multipart/form-data; boundary=",
            VOICE_CONTENT_TYPE + "; BoUnDaRy=other",
            "multipart/form-data; boundary = " + BOUNDARY, VOICE_CONTENT_TYPE + "; ext= value",
            "multipart/form-data; boundary*=UTF-8''" + BOUNDARY,
            "multipart/form-data; boundary=other-boundary; BoUnDaRy*=UTF-8''" + BOUNDARY,
            "multipart/form-data; boundary*=UTF-8''other-boundary; boundary=" + BOUNDARY
    })
    void rejectsInvalidVoiceContentTypeBeforeReadingUpload(String type) throws Exception {
        var fixture = fixture(true);
        var key = UUID.randomUUID();
        var token = csrf(fixture);
        var body = multipart(key, audio, "audio/webm", "");
        var accesses = multipartRequests.watchRequest(fixture.path());

        assertVoiceHeaderRejected(send(fixture, body, token, true, type), fixture, accesses);

        assertVoiceUploadAcceptedAndReplayed(fixture, key, token, body, 2);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/v1/children", "/api/v1/children/33333333-3333-4333-8333-333333333333/conversations"})
    void rejectsRepeatedJsonContentTypeBeforeCsrf(String path) throws Exception {
        // 동일한 헤더 두 줄을 유지하도록 실제 HTTP 요청을 사용한다.
        var request = HttpRequest.newBuilder(uri(path)).header(HttpHeaders.CONTENT_TYPE, "application/json")
                .header(HttpHeaders.CONTENT_TYPE, "application/json").POST(HttpRequest.BodyPublishers.ofString("{}"));
        error(send(request), 415, "UNSUPPORTED_MEDIA_TYPE");
    }

    @ParameterizedTest
    @ValueSource(strings = {"multipart/form-data", "multipart/form-data; ext=\"=?utf-8?B?x?=\""})
    void reportsMissingBoundaryAsInvalidBody(String type) throws Exception {
        var fixture = fixture(true);
        var body = multipart(UUID.randomUUID(), audio, "audio/webm", "");
        assertBodyValidationError(send(fixture, body, csrf(fixture), true, type));
        assertThat(count(fixture)).isZero();
        verifyNoInteractions(validator, turns, context, gateway);
    }

    @Test
    void malformedVoiceParameterPrecedesSizeAndCsrf() throws Exception {
        var fixture = fixture(true);
        var accesses = multipartRequests.watchRequest(fixture.path());
        var token = csrf(fixture);
        for (int size : new int[] {0, 11 * 1024 * 1024 + 1}) {
            var response = send(fixture, new byte[size], token, false, VOICE_CONTENT_TYPE + UNCLOSED_PARAMETER);
            assertVoiceHeaderRejected(response, fixture, accesses);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "\\\\", "\\\\\\\\", "\\\"", "; part=demo", "; q = 1"})
    void acceptsCompleteQuotedParametersOnRequestAndBothParts(String suffix) throws Exception {
        var fixture = fixture(true);
        var key = UUID.randomUUID();
        var parameter = "; ext=\"x" + suffix + "\"";
        var body = multipart(key.toString(), audio, "audio/webm" + parameter, "",
                KEY_DISPOSITION + parameter, AUDIO_DISPOSITION + parameter, "Content-Type: text/plain" + parameter + "\r\n");

        accepted(send(fixture, body, csrf(fixture), true, VOICE_CONTENT_TYPE + parameter), fixture, key);

        verify(gateway).request(any());
        verify(uploads, timeout(5000)).release();
        assertUploadFilesCleaned();
    }

    @ParameterizedTest
    @ValueSource(strings = {"A B ", "ABC;123", "", "01234567890123456789012345678901234567890123456789012345678901234567890"})
    void rejectsInvalidBoundaryBeforeReadingMatchingBody(String boundary) throws Exception {
        var fixture = fixture(true);
        var token = csrf(fixture);
        var key = UUID.randomUUID();
        var body = multipart(key.toString(), audio, "audio/webm", "", KEY_DISPOSITION, AUDIO_DISPOSITION, "", boundary);
        var accesses = multipartRequests.watchRequest(fixture.path());

        var response = send(fixture, body, token, true, "multipart/form-data; boundary=\"" + boundary + "\"");

        assertVoiceHeaderRejected(response, fixture, accesses);
        accepted(post(fixture, key, audio), fixture, key);
    }

    @ParameterizedTest
    @ValueSource(strings = {"A,B", "A B", "A+B'(x):?=,/z", "a =?utf-8?Q?hi?=",
            "=?utf-8?Q?hello?=", "=?UTF-8?B?aGVsbG8=?=",
            "=?utf-8?B?x?=", "0123456789012345678901234567890123456789012345678901234567890123456789"})
    void acceptsValidQuotedVoiceBoundary(String boundary) throws Exception {
        var fixture = fixture(true);
        var key = UUID.randomUUID();
        var body = multipart(key.toString(), audio, "audio/webm", "", KEY_DISPOSITION, AUDIO_DISPOSITION, "", boundary);

        accepted(send(fixture, body, csrf(fixture), true, "multipart/form-data; boundary=\"" + boundary + "\""), fixture, key);

        verify(gateway).request(any());
        verify(uploads, timeout(5000)).release();
        assertUploadFilesCleaned();
    }

    @ParameterizedTest
    @ValueSource(strings = {"=?utf-8?Q?hello?=", "=?UTF-8?B?aGVsbG8=?="})
    void rejectsBodyUsingDecodedInsteadOfDeclaredBoundary(String boundary) throws Exception {
        var fixture = fixture(true);
        var key = UUID.randomUUID();
        var body = multipart(key.toString(), audio, "audio/webm", "", KEY_DISPOSITION, AUDIO_DISPOSITION, "", "hello");
        var response = send(fixture, body, csrf(fixture), true, "multipart/form-data; boundary=\"" + boundary + "\"");

        error(response, 400, "VALIDATION_FAILED");
        assertThat(count(fixture)).isZero();
        verifyNoInteractions(validator, turns, context, gateway);
        assertUploadFilesCleaned();
        accepted(post(fixture, key, audio), fixture, key);
    }

    @ParameterizedTest
    @ValueSource(strings = {VOICE_CONTENT_TYPE + "; ext=\"=?utf-8?B?x?=\"",
            "multipart/form-data; boundary=\"scrum\\-87-test-boundary\""})
    void preservesBoundaryAfterUnquotingOnlyTheDeclaredValue(String type) throws Exception {
        var fixture = fixture(true);
        var key = UUID.randomUUID();
        var body = multipart(key, audio, "audio/webm", "");

        accepted(send(fixture, body, csrf(fixture), true, type), fixture, key);
        assertThat(count(fixture)).isOne();
        verify(gateway).request(any());
        assertUploadFilesCleaned();
    }

    @Test
    void repeatedVoiceContentTypePrecedesDeclaredSizeAndCsrfButFollowsRateLimit() throws Exception {
        var fixture = fixture(true);
        var accesses = multipartRequests.watchRequest(fixture.path());
        var oversized = new byte[11 * 1024 * 1024 + 1];
        var request = duplicateContentTypeRequest(fixture, oversized, VOICE_CONTENT_TYPE, "application/json");

        assertVoiceHeaderRejected(send(request), fixture, accesses);

        doThrow(new AuthRateLimitException(30)).when(rateLimits).reserve(any());
        var limited = send(duplicateContentTypeRequest(fixture, new byte[0], VOICE_CONTENT_TYPE, "application/json"));
        error(limited, 429, "RATE_LIMITED");
        assertThat(limited.headers().firstValue("Retry-After")).contains("30");
        assertVoiceUploadUnread(fixture, accesses);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void part1MultipartChecksEntireBodySizeBeforeRejectingContentType(boolean chunked) throws Exception {
        var path = "/api/v1/children";
        var accesses = multipartRequests.watch(path);
        var key = UUID.randomUUID();
        int overhead = multipart(key, new byte[0], "audio/webm", "").length;
        var atLimit = multipart(key, new byte[16_384 - overhead], "audio/webm", "");
        var overLimit = multipart(key, new byte[16_385 - overhead], "audio/webm", "");

        error(send(multipartRequest(path, "POST", atLimit, chunked)), 415, "UNSUPPORTED_MEDIA_TYPE");
        error(send(multipartRequest(path, "POST", overLimit, chunked)), 413, "REQUEST_TOO_LARGE");

        doThrow(new AuthRateLimitException(30)).when(rateLimits).reserve(any());
        var limited = send(multipartRequest(path, "POST", overLimit, chunked));
        error(limited, 429, "RATE_LIMITED");
        assertThat(limited.headers().firstValue("Retry-After")).contains("30");

        assertThat(accesses.get()).isZero();
        assertUploadFilesCleaned();
        verifyNoInteractions(uploads, validator, context, gateway);
    }

    @ParameterizedTest
    @CsvSource({"resume, false", "resume, true", "end, false", "end, true"})
    void conversationActionChecksCsrfAndLoginBeforeRejectingMultipartBody(String action, boolean chunked) throws Exception {
        var fixture = fixture(true);
        var path = "/api/v1/children/%s/conversations/%s/%s".formatted(fixture.childId(), fixture.conversationId(), action);
        var accesses = multipartRequests.watch(path);
        var body = multipart(UUID.randomUUID(), audio, "audio/webm", "");
        var token = csrf(fixture);
        var csrfCookie = "XSRF-TOKEN=" + token;
        var authenticatedCookies = fixture.cookie() + "; " + csrfCookie;

        error(send(multipartRequest(path, "POST", body, chunked).header("Cookie", authenticatedCookies)), 403, "CSRF_INVALID");
        error(send(multipartRequest(path, "POST", body, chunked).header("Cookie", csrfCookie).header("X-XSRF-TOKEN", token)),
                401, "AUTHENTICATION_REQUIRED");
        var rejected = send(multipartRequest(path, "POST", body, chunked)
                .header("Cookie", authenticatedCookies).header("X-XSRF-TOKEN", token));
        error(rejected, 400, "VALIDATION_FAILED");
        var fields = JSON.readTree(rejected.body()).path("error").path("fields");
        assertThat(fields.size()).isEqualTo(1);
        assertThat(fields.path(0).path("field").stringValue()).isEqualTo("body");
        assertThat(accesses.get()).isZero();

        var empty = send(HttpRequest.newBuilder(uri(path)).timeout(Duration.ofSeconds(25))
                .header("Cookie", authenticatedCookies).header("X-XSRF-TOKEN", token)
                .POST(HttpRequest.BodyPublishers.noBody()));
        assertThat(empty.statusCode()).as(empty.body()).isEqualTo(200);
        assertThat(accesses.get()).isZero();
        assertUploadFilesCleaned();
        verifyNoInteractions(uploads, validator, context, gateway);
    }

    @ParameterizedTest
    @CsvSource({"GET, /oauth2/authorization/google, false", "GET, /oauth2/authorization/google, true",
            "GET, /login/oauth2/code/google, false", "GET, /login/oauth2/code/google, true",
            "GET, /api/v1/children/%s/conversations, false", "GET, /api/v1/children/%s/conversations, true",
            "HEAD, /api/v1/children/%s/conversations, false", "HEAD, /api/v1/children/%s/conversations, true"})
    void rejectsMultipartBeforeOAuthOrGuardianCanReadParameters(String method, String pathTemplate, boolean chunked) throws Exception {
        var fixture = fixture(true);
        var path = pathTemplate.formatted(fixture.childId());
        var accesses = multipartRequests.watch(path);
        var body = multipart(UUID.randomUUID(), audio, "audio/webm", "");
        var response = send(multipartRequest(path, method, body, chunked).header("Cookie", fixture.cookie()));
        if ("HEAD".equals(method)) {
            assertThat(response.statusCode()).isEqualTo(415);
        }
        else {
            error(response, 415, "UNSUPPORTED_MEDIA_TYPE");
        }

        assertThat(accesses.get()).isZero();
        assertUploadFilesCleaned();
        verifyNoInteractions(uploads, validator, context, gateway);
    }

    @Test
    void acceptsChunkedVoicePostWithCsrfAndSession() throws Exception {
        var fixture = fixture(true);
        var token = csrf(fixture);
        var key = UUID.randomUUID();
        var body = multipart(key, audio, "audio/webm", "");

        accepted(send(multipartRequest(fixture.path(), "POST", body, true)
                .header("Cookie", fixture.cookie() + "; XSRF-TOKEN=" + token).header("X-XSRF-TOKEN", token)), fixture, key);

        verify(gateway).request(any());
        verify(uploads, timeout(5000)).release();
        assertUploadFilesCleaned();
    }

    @Test
    void returnsSlotsAndDeletesFilesAfterSuccessReplayAndInputFailures() throws Exception {
        var fixture = fixture(true);
        var key = UUID.randomUUID();
        var token = csrf(fixture);
        var extra = "--" + BOUNDARY + "\r\nContent-Disposition: form-data; name=\"extra\"\r\n\r\nvalue\r\n";

        accepted(post(fixture, key, audio), fixture, key);
        assertUploadFilesCleaned();
        accepted(post(fixture, key, audio), fixture, key);
        verify(validator).validate(audio);
        assertUploadFilesCleaned();
        error(send(fixture, multipart(UUID.randomUUID(), audio, "audio/webm", extra), token, true), 400, "VALIDATION_FAILED");
        assertUploadFilesCleaned();
        var corrupt = fixture(true);
        error(post(corrupt, UUID.randomUUID(), Arrays.copyOf(audio, audio.length - 4)), 415, "AUDIO_FORMAT_UNSUPPORTED");
        assertThat(count(corrupt)).isZero();
        assertUploadFilesCleaned();

        verify(uploads, timeout(5000).times(4)).release();
        verify(gateway).request(any());
        var next = fixture(true);
        var nextKey = UUID.randomUUID();
        accepted(post(next, nextKey, audio), next, nextKey);
        assertUploadFilesCleaned();
    }

    @Test
    void twoConcurrentPrechecksStillProduceOneTurnAndOneMockCall() throws Exception {
        var fixture = fixture(true);
        var key = UUID.randomUUID();
        var csrf = csrf(fixture);
        var bothDecoding = new CountDownLatch(2);
        doAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            bothDecoding.countDown();
            assertThat(bothDecoding.await(10, TimeUnit.SECONDS)).isTrue();
            return invocation.callRealMethod();
        }).when(validator).validate(any(byte[].class));

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = executor.submit(() -> send(fixture, multipart(key, audio, "audio/webm", ""), csrf, true));
            var second = executor.submit(() -> send(fixture, multipart(key, audio, "audio/webm", ""), csrf, true));
            assertThat(accepted(first.get(20, TimeUnit.SECONDS), fixture, key))
                    .isEqualTo(accepted(second.get(20, TimeUnit.SECONDS), fixture, key));
        }
        assertThat(count(fixture)).isEqualTo(1);
        verify(gateway).request(any());
    }

    @Test
    void rejectsDeletedJdbcSessionDuringDecodingBeforeInsertingATurn() throws Exception {
        var fixture = fixture(true);
        doAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            sessions.deleteById(fixture.sessionId());
            return invocation.callRealMethod();
        }).when(validator).validate(any(byte[].class));

        error(post(fixture, UUID.randomUUID(), audio), 401, "AUTHENTICATION_REQUIRED");

        assertOnlyJdbcSessionDeleted(fixture);
        assertThat(count(fixture)).isZero();
        verify(turns, never()).insertProcessing(any(), any(), any(), anyString(), anyInt(), any(), any());
        verifyNoInteractions(context, gateway);
    }

    @ParameterizedTest
    @CsvSource({"true, false", "false, false", "true, true", "false, true"})
    void rejectsDeletedJdbcSessionAfterWaitingForAConflictingTurn(boolean sameKey, boolean afterDecode) throws Exception {
        var fixture = fixture(true);
        var firstKey = UUID.randomUUID();
        var requestKey = sameKey ? firstKey : UUID.randomUUID();
        var token = csrf(fixture);
        var decoding = new CountDownLatch(1);
        var proceedAfterDecode = new CountDownLatch(1);
        var heldTurnLock = new CountDownLatch(1);
        var releaseTurnLock = new CountDownLatch(1);
        var reachedLockCheck = new CountDownLatch(1);
        var waiter = new AtomicInteger();
        var blocker = new AtomicInteger();
        if (afterDecode) {
            doAnswer(invocation -> {
                invocation.callRealMethod();
                if (Arrays.equals(invocation.<byte[]>getArgument(0), audio)) {
                    decoding.countDown();
                    awaitStage(proceedAfterDecode);
                }
                return null;
            }).when(validator).validate(any(byte[].class));
        }

        try (var worker = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                var pending = afterDecode ? worker.submit(() ->
                        send(fixture, multipart(requestKey, audio, "audio/webm", ""), token, true)) : null;
                if (afterDecode) {
                    awaitStage(decoding);
                }
                accepted(post(fixture, firstKey, paddedAudio(4096)), fixture, firstKey);
                doAnswer(invocation -> {
                    waiter.set(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                    reachedLockCheck.countDown();
                    return invocation.callRealMethod();
                }).when(AopTestUtils.<ConversationRepository>getUltimateTargetObject(conversations)).findForUpdate(any(), any());
                var lock = worker.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(_ -> {
                    jdbc.queryForList("SELECT id FROM conversation_turns WHERE conversation_id = ? FOR UPDATE", fixture.conversationId());
                    blocker.set(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                    heldTurnLock.countDown();
                    awaitStage(releaseTurnLock);
                }));
                awaitStage(heldTurnLock);
                if (pending == null) {
                    pending = worker.submit(() -> send(fixture, multipart(requestKey, audio, "audio/webm", ""), token, true));
                }
                proceedAfterDecode.countDown();
                awaitStage(reachedLockCheck);
                assertDatabaseWaiters(List.of(waiter.get()), blocker.get());
                // 발화 잠금을 기다리는 동안 JDBC 세션만 폐기하고 업무 문맥과 연결은 유지한다.
                sessions.deleteById(fixture.sessionId());
                releaseTurnLock.countDown();
                lock.get(5, TimeUnit.SECONDS);
                error(pending.get(5, TimeUnit.SECONDS), 401, "AUTHENTICATION_REQUIRED");
            }
            finally {
                proceedAfterDecode.countDown();
                releaseTurnLock.countDown();
            }
        }

        assertOnlyJdbcSessionDeleted(fixture);
        assertThat(count(fixture)).isEqualTo(1);
        assertThat(state(fixture)).isEqualTo("PROCESSING");
        assertThat(deadline(fixture)).isEqualTo(NOW.plusSeconds(20));
        verify(validator, times(afterDecode ? 2 : 1)).validate(any(byte[].class));
        verify(context).read(any());
        verify(gateway).request(any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void checksJdbcSessionBeforeReturningNotFoundAfterWaitingForAccountLock(boolean missingChild) throws Exception {
        var fixture = fixture(true);
        var missing = new Fixture(fixture.accountId(), missingChild ? UUID.randomUUID() : fixture.childId(),
                missingChild ? fixture.conversationId() : UUID.randomUUID(), fixture.sessionId(), fixture.cookie());
        var token = csrf(fixture);
        var body = multipart(UUID.randomUUID(), audio, "audio/webm", "");
        error(send(missing, body, token, true), 404, "RESOURCE_NOT_FOUND");

        var waiting = new CompletableFuture<Integer>();
        doAnswer(invocation -> {
            waiting.complete(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
            return invocation.callRealMethod();
        }).when(AopTestUtils.<SessionSecurityRepository>getUltimateTargetObject(sessionSecurity))
                .requireCurrentContextForUpdate(any(), any());

        try (var worker = Executors.newVirtualThreadPerTaskExecutor()) {
            var pending = new TransactionTemplate(transactions).execute(_ -> {
                jdbc.queryForList("SELECT id FROM accounts WHERE id = ? FOR UPDATE", fixture.accountId());
                int blocker = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
                var attempt = worker.submit(() -> send(missing, body, token, true));
                awaitAccountLockAndDeleteSession(waiting, blocker, fixture);
                return attempt;
            });
            error(pending.get(5, TimeUnit.SECONDS), 401, "AUTHENTICATION_REQUIRED");
        }

        assertOnlyJdbcSessionDeleted(fixture);
        assertThat(count(fixture)).isZero();
        verify(validator, never()).validate(any(byte[].class));
        verifyNoInteractions(context, gateway);
    }

    private void awaitAccountLockAndDeleteSession(CompletableFuture<Integer> waiting, int blocker, Fixture fixture) {
        try {
            assertDatabaseWaiters(List.of(waiting.orTimeout(5, TimeUnit.SECONDS).join()), blocker);
            // 계정 잠금을 유지한 상태에서 JDBC 세션만 폐기한다.
            sessions.deleteById(fixture.sessionId());
        }
        catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new AssertionError("계정 잠금 대기가 중단되었습니다.", failure);
        }
    }

    @ParameterizedTest
    @CsvSource({"false, false", "false, true", "true, false", "true, true"})
    void checksJdbcSessionBeforeServiceHoursAfterWaitingForAcceptanceLock(boolean waitForLink, boolean expireSession)
            throws Exception {
        var fixture = fixture(true);
        var clock = new AtomicReference<>(NOW);
        var waitingForLock = new CountDownLatch(1);
        var lockHeld = new CountDownLatch(1);
        var releaseLock = new CountDownLatch(1);
        var waiter = new AtomicInteger();
        var blocker = new AtomicInteger();
        var token = csrf(fixture);
        var body = multipart(UUID.randomUUID(), audio, "audio/webm", "");
        doAnswer(_ -> clock.get()).when(conversations).currentTime();
        doAnswer(invocation -> {
            waiter.set(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
            waitingForLock.countDown();
            return invocation.callRealMethod();
        }).when(AopTestUtils.<ConversationRepository>getUltimateTargetObject(conversations)).findForUpdate(any(), any());

        try (var worker = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                var lock = worker.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(_ -> {
                    var lockQuery = waitForLink
                            ? "SELECT session_security_id FROM conversation_session_links WHERE conversation_id = ? FOR UPDATE"
                            : "SELECT id FROM conversations WHERE id = ? FOR UPDATE";
                    jdbc.queryForList(lockQuery, fixture.conversationId());
                    blocker.set(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                    lockHeld.countDown();
                    awaitStage(releaseLock);
                }));
                awaitStage(lockHeld);
                var pending = worker.submit(() -> send(fixture, body, token, true));
                awaitStage(waitingForLock);
                assertDatabaseWaiters(List.of(waiter.get()), blocker.get());
                // 업무 문맥을 유지한 채 자정에 도달하고, 만료 사례에서만 JDBC 세션의 유휴 시간을 초과시킨다.
                clock.set(MIDNIGHT);
                if (expireSession) {
                    long accessedAt = Instant.now().minusSeconds(60).toEpochMilli();
                    assertThat(jdbc.update("""
                            UPDATE SPRING_SESSION SET MAX_INACTIVE_INTERVAL = 1, LAST_ACCESS_TIME = ?, EXPIRY_TIME = ?
                            WHERE SESSION_ID = ?
                            """, accessedAt, accessedAt + 1_000, fixture.sessionId())).isEqualTo(1);
                }
                releaseLock.countDown();
                lock.get(5, TimeUnit.SECONDS);
                var response = pending.get(5, TimeUnit.SECONDS);
                if (expireSession) {
                    error(response, 401, "AUTHENTICATION_REQUIRED");
                    assertThat(jdbc.queryForObject("SELECT status FROM conversations WHERE id = ?",
                            String.class, fixture.conversationId())).isEqualTo("ACTIVE");
                }
                else {
                    error(response, 403, "SERVICE_HOURS_CLOSED");
                    assertMidnightEnd(fixture, MIDNIGHT, 1);
                }
            }
            finally {
                releaseLock.countDown();
            }
        }

        assertThat(count(fixture)).isZero();
        verify(validator, never()).validate(any(byte[].class));
        verifyNoInteractions(context, gateway);
    }

    @Test
    void rollsBackTurnWhenConcurrentJdbcSessionDeletionCommitsFirst() throws Exception {
        var fixture = fixture(true);
        var reachedInsert = new CountDownLatch(1);
        var deletionStarted = new CountDownLatch(1);
        var allowDeletionCommit = new CountDownLatch(1);
        var acceptancePid = new AtomicInteger();
        var deletionPid = new AtomicInteger();
        doAnswer(invocation -> {
            var inserted = invocation.callRealMethod();
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
            assertThat(count(fixture)).isEqualTo(1);
            acceptancePid.set(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
            reachedInsert.countDown();
            awaitStage(deletionStarted);
            return inserted;
        }).when(AopTestUtils.<ConversationTurnRepository>getUltimateTargetObject(turns))
                .insertProcessing(any(), any(), any(), anyString(), anyInt(), any(), any());

        try (var worker = Executors.newVirtualThreadPerTaskExecutor()) {
            var pending = worker.submit(() -> post(fixture, UUID.randomUUID(), audio));
            var deletion = worker.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(_ -> {
                awaitStage(reachedInsert);
                deletionPid.set(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                assertThat(jdbc.update("DELETE FROM SPRING_SESSION WHERE SESSION_ID = ?", fixture.sessionId())).isEqualTo(1);
                deletionStarted.countDown();
                awaitStage(allowDeletionCommit);
            }));
            try {
                awaitStage(deletionStarted);
                assertDatabaseWaiters(List.of(acceptancePid.get()), deletionPid.get());
                assertThat(count(fixture)).isZero();
                verifyNoInteractions(context, gateway);
            }
            finally {
                allowDeletionCommit.countDown();
            }
            deletion.get(5, TimeUnit.SECONDS);
            error(pending.get(5, TimeUnit.SECONDS), 401, "AUTHENTICATION_REQUIRED");
        }

        assertOnlyJdbcSessionDeleted(fixture);
        assertThat(count(fixture)).isZero();
        verifyNoInteractions(context, gateway);
    }

    @Test
    void returnsExisting503WhenJdbcSessionCannotBeReadForAcceptance() throws Exception {
        var fixture = fixture(true);
        doThrow(new DataAccessResourceFailureException("저장 세션 조회 시험용 내부 오류"))
                .when(AopTestUtils.<TransactionalStoredSessionLookup>getUltimateTargetObject(storedSessions))
                .findById(fixture.sessionId());

        error(post(fixture, UUID.randomUUID(), audio), 503, "AUTH_STATE_UNAVAILABLE");

        assertThat(count(fixture)).isZero();
        verify(turns, never()).insertProcessing(any(), any(), any(), anyString(), anyInt(), any(), any());
        verifyNoInteractions(context, gateway);
    }

    private void assertOnlyJdbcSessionDeleted(Fixture fixture) {
        assertThat(jdbc.queryForObject("SELECT count(*) FROM SPRING_SESSION WHERE SESSION_ID = ?",
                Integer.class, fixture.sessionId())).isZero();
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM session_security s
                JOIN conversation_session_links l ON l.session_security_id = s.id
                WHERE s.account_id = ? AND l.conversation_id = ? AND s.revoked_at IS NULL
                """, Integer.class, fixture.accountId(), fixture.conversationId())).isEqualTo(1);
    }

    @ParameterizedTest
    @CsvSource({"19,false", "20,false", "21,false", "20,true"})
    void commitsReplayTimeoutBeforeLogoutDuringRenewal(int seconds, boolean afterDecode) throws Exception {
        var fixture = fixture(true);
        var peer = linkedSession(fixture);
        var key = UUID.randomUUID();
        var token = csrf(fixture);
        var checkedAt = NOW.plusSeconds(seconds);
        if (afterDecode) {
            // 첫 조회 뒤 다른 세션이 같은 키를 먼저 접수하면 디코딩 후 재검사에서만 기존 발화를 만난다.
            doAnswer(invocation -> {
                accepted(post(peer, key, audio), peer, key);
                doReturn(checkedAt).when(conversations).currentTime();
                return invocation.callRealMethod();
            }).doCallRealMethod().when(validator).validate(any(byte[].class));
        } else {
            accepted(post(fixture, key, audio), fixture, key);
            doReturn(checkedAt).when(conversations).currentTime();
        }
        var replay = voiceUploadRequest(fixture, multipart(key, audio, "audio/webm", ""), token, false).build();
        var logout = HttpRequest.newBuilder(uri("/api/v1/auth/logout")).timeout(Duration.ofSeconds(5))
                .header("Cookie", fixture.cookie() + "; XSRF-TOKEN=" + token).header("X-XSRF-TOKEN", token)
                .POST(HttpRequest.BodyPublishers.noBody()).build();
        var response = CookieRenewalGate.send(sessions, fixture.sessionId(), replay, client -> {
            var loggedOut = client.sendAsync(logout, HttpResponse.BodyHandlers.discarding()).join();
            assertThat(loggedOut.statusCode()).isEqualTo(204);
        });
        var turn = turnId(fixture);
        error(response, 401, "AUTHENTICATION_REQUIRED");
        assertThat(response.body()).doesNotContain(turn.toString(), "AI_TIMEOUT", "statusUrl");
        assertThat(response.headers().allValues("Set-Cookie")).noneMatch(value -> value.contains("Max-Age=31536000"));
        assertThat(deadline(fixture)).isEqualTo(NOW.plusSeconds(20));
        verify(gateway).request(any());
        if (seconds < 20) {
            assertThat(state(fixture)).isEqualTo("PROCESSING");
            error(post(peer, UUID.randomUUID(), audio), 409, "TURN_IN_PROGRESS");
            assertThat(count(fixture)).isOne();
            return;
        }
        assertThat(state(fixture)).isEqualTo("FAILED");
        assertThat(turnError(fixture)).isEqualTo("AI_TIMEOUT");
        assertThat(jdbc.queryForObject("SELECT completed_at FROM conversation_turns WHERE id = ?",
                OffsetDateTime.class, turn)).isEqualTo(checkedAt);
        assertNextTurnAfterTimeout(peer, turn);
    }

    @ParameterizedTest
    @CsvSource({"true,false,false", "false,true,false", "true,true,false",
            "true,false,true", "false,true,true", "true,true,true"})
    void rechecksAccessAfterWaitingForTimeoutUpdate(boolean deleteSession, boolean closeHours, boolean dueDuringRenewal)
            throws Exception {
        var fixture = fixture(true);
        var peer = linkedSession(fixture);
        var key = UUID.randomUUID();
        var token = csrf(fixture);
        var body = multipart(key, audio, "audio/webm", "");
        accepted(send(fixture, body, token, true), fixture, key);
        var turn = turnId(fixture);
        var expired = NOW.plusSeconds(21);
        var clock = new AtomicReference<>(dueDuringRenewal ? NOW.plusSeconds(19) : expired);
        doAnswer(_ -> clock.get()).when(conversations).currentTime();

        try (var worker = Executors.newVirtualThreadPerTaskExecutor()) {
            var pending = new TransactionTemplate(transactions).execute(_ -> {
                // SELECT FOR UPDATE는 통과시키고 만료 UPDATE만 대기시킨다.
                jdbc.execute("LOCK TABLE conversation_turns IN SHARE MODE");
                int blocker = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
                var attempt = worker.submit(() -> {
                    if (!dueDuringRenewal) {
                        return send(fixture, body, token, true);
                    }
                    // 갱신 중 기한을 넘기면 응답 검증 트랜잭션에서 처음 만료를 확인한다.
                    var replay = voiceUploadRequest(fixture, body, token, false).build();
                    return CookieRenewalGate.send(sessions, fixture.sessionId(), replay, _ -> clock.set(expired));
                });
                await().atMost(Duration.ofSeconds(10)).until(() -> jdbc.queryForObject("""
                        SELECT EXISTS (SELECT FROM pg_locks WHERE relation = 'conversation_turns'::regclass
                        AND mode = 'RowExclusiveLock' AND NOT granted AND ? = ANY(pg_blocking_pids(pid)))
                        """, Boolean.class, blocker));
                if (deleteSession) {
                    sessions.deleteById(fixture.sessionId());
                }
                if (closeHours) {
                    clock.set(MIDNIGHT);
                }
                return attempt;
            });
            var response = pending.get(5, TimeUnit.SECONDS);
            error(response, deleteSession ? 401 : 403, deleteSession ? "AUTHENTICATION_REQUIRED" : "SERVICE_HOURS_CLOSED");
            assertThat(response.body()).doesNotContain(turn.toString(), "AI_TIMEOUT");
            assertThat(response.headers().allValues("Set-Cookie")).noneMatch(value -> value.contains("Max-Age=31536000"));
        }
        assertThat(count(fixture)).isOne();
        assertThat(state(fixture)).isEqualTo("FAILED");
        assertThat(turnError(fixture)).isEqualTo("AI_TIMEOUT");
        assertThat(deadline(fixture)).isEqualTo(NOW.plusSeconds(20));
        assertThat(jdbc.queryForObject("SELECT completed_at FROM conversation_turns WHERE id = ?",
                OffsetDateTime.class, turn)).isEqualTo(expired);
        verify(gateway).request(any());

        if (closeHours && !deleteSession) {
            assertMidnightEnd(fixture, MIDNIGHT, 2);
        }
        // 유효한 세션이 처음 자정을 관측하면 403, 종료 커밋 이후의 요청은 409다.
        if (closeHours) {
            var next = post(peer, UUID.randomUUID(), audio);
            error(next, deleteSession ? 403 : 409, deleteSession ? "SERVICE_HOURS_CLOSED" : "CONVERSATION_ENDED");
            assertMidnightEnd(fixture, MIDNIGHT, 2);
            assertThat(count(fixture)).isOne();
            verify(gateway).request(any());
            return;
        }
        assertNextTurnAfterTimeout(peer, turn);
    }

    private void assertNextTurnAfterTimeout(Fixture fixture, UUID turn) throws Exception {
        var nextKey = UUID.randomUUID();
        var next = post(fixture, nextKey, audio);
        assertThat(next.statusCode()).as(next.body()).isEqualTo(202);
        var data = JSON.readTree(next.body()).path("data");
        assertThat(data.path("clientRequestId").stringValue()).isEqualTo(nextKey.toString());
        assertThat(data.path("status").stringValue()).isEqualTo("PROCESSING");
        var nextTurn = UUID.fromString(data.path("turnId").stringValue());
        assertThat(nextTurn).isNotEqualTo(turn);
        assertThat(jdbc.queryForList("""
                SELECT id FROM conversation_turns WHERE conversation_id = ? AND
                  ((sequence = 1 AND status = 'FAILED' AND error_code = 'AI_TIMEOUT')
                  OR (sequence = 2 AND status = 'PROCESSING' AND client_request_id = ?))
                ORDER BY sequence
                """, UUID.class, fixture.conversationId(), nextKey)).containsExactly(turn, nextTurn);
        assertThat(count(fixture)).isEqualTo(2);
        verify(gateway, times(2)).request(any());
    }

    @Test
    void rollsBackMidnightClosureIfSessionDisappearsWhileWaitingForLinks() throws Exception {
        var fixture = fixture(true);
        var peer = linkedSession(fixture);
        var token = csrf(fixture);
        var body = multipart(UUID.randomUUID(), audio, "audio/webm", "");
        doReturn(MIDNIGHT).when(conversations).currentTime();
        try (var worker = Executors.newVirtualThreadPerTaskExecutor()) {
            var pending = new TransactionTemplate(transactions).execute(_ -> {
                // 첫 시각 판정은 통과시키고 종료 조정기의 연결 잠금만 대기시킨다.
                jdbc.queryForList("SELECT session_security_id FROM conversation_session_links WHERE conversation_id = ? FOR UPDATE",
                        fixture.conversationId());
                var attempt = worker.submit(() -> send(fixture, body, token, true));
                int blocker = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
                await().atMost(Duration.ofSeconds(10)).until(() -> jdbc.queryForObject("""
                        SELECT EXISTS (SELECT FROM pg_locks WHERE NOT granted AND ? = ANY(pg_blocking_pids(pid)))
                        """, Boolean.class, blocker));
                sessions.deleteById(fixture.sessionId());
                return attempt;
            });
            error(pending.get(5, TimeUnit.SECONDS), 401, "AUTHENTICATION_REQUIRED");
        }
        assertThat(jdbc.queryForObject("SELECT status FROM conversations WHERE id = ?", String.class, fixture.conversationId()))
                .isEqualTo("ACTIVE");
        error(post(peer, UUID.randomUUID(), audio), 403, "SERVICE_HOURS_CLOSED");
        assertMidnightEnd(fixture, MIDNIGHT, 2);
        assertThat(count(fixture)).isZero();
        verifyNoInteractions(context, gateway);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void drainsTurnAcrossMidnightWithoutExtendingDeadlineOrRecovery(boolean duringDispatch) throws Exception {
        var fixture = fixture(true);
        var peer = linkedSession(fixture);
        var clock = new AtomicReference<>(MIDNIGHT.minusSeconds(5));
        doAnswer(_ -> clock.get()).when(conversations).currentTime();
        if (duringDispatch) {
            doAnswer(invocation -> {
                clock.set(MIDNIGHT);
                return invocation.callRealMethod();
            }).when(gateway).request(any());
        }
        var key = UUID.randomUUID();
        var first = post(fixture, key, audio);
        if (duringDispatch) {
            error(first, 403, "SERVICE_HOURS_CLOSED");
            assertThat(first.body()).doesNotContain("statusUrl", turnId(fixture).toString());
        }
        else {
            accepted(first, fixture, key);
            clock.set(MIDNIGHT);
            error(post(peer, UUID.randomUUID(), audio), 403, "SERVICE_HOURS_CLOSED");
        }
        var originalDeadline = MIDNIGHT.plusSeconds(15);
        assertThat(deadline(fixture)).isEqualTo(originalDeadline);
        assertThat(state(fixture)).isEqualTo("PROCESSING");
        assertThat(jdbc.queryForObject("""
                SELECT status = 'CLOSING' AND end_reason = 'MIDNIGHT' AND end_requested_at = scheduled_end_at
                    AND ended_at IS NULL FROM conversations WHERE id = ?
                """, Boolean.class, fixture.conversationId())).isTrue();
        assertThat(jdbc.queryForObject("SELECT count(end_recovery_until) FROM conversation_session_links WHERE conversation_id = ?",
                Integer.class, fixture.conversationId())).isZero();

        clock.set(originalDeadline);
        error(post(peer, key, audio), 403, "SERVICE_HOURS_CLOSED");
        assertThat(turnError(fixture)).isEqualTo("AI_TIMEOUT");
        assertThat(deadline(fixture)).isEqualTo(originalDeadline);
        assertMidnightEnd(fixture, originalDeadline, 2);
        clock.set(originalDeadline.plusSeconds(1));
        error(post(fixture, key, audio), 409, "CONVERSATION_ENDED");
        assertMidnightEnd(fixture, originalDeadline, 2);
        verify(gateway).request(any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rechecksSessionBeforeReturningMissingTurn(boolean deleteSession) throws Exception {
        var fixture = fixture(true);
        var key = UUID.randomUUID();
        accepted(post(fixture, key, audio), fixture, key);
        var turn = turnId(fixture);
        var deletion = new TransactionTemplate(transactions);
        deletion.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        doAnswer(invocation -> {
            // 대화 확인을 마친 뒤 재전송 대상 발화를 읽기 전에 별도 트랜잭션에서 삭제한다.
            deletion.executeWithoutResult(_ -> {
                jdbc.update("DELETE FROM conversation_turns WHERE id = ?", turn);
                if (deleteSession) {
                    sessions.deleteById(fixture.sessionId());
                }
            });
            return invocation.callRealMethod();
        }).when(AopTestUtils.<ConversationTurnRepository>getUltimateTargetObject(turns))
                .findForUpdate(fixture.conversationId(), turn);

        var response = post(fixture, key, audio);
        error(response, deleteSession ? 401 : 404, deleteSession ? "AUTHENTICATION_REQUIRED" : "RESOURCE_NOT_FOUND");
        assertThat(response.body()).doesNotContain(turn.toString(), "statusUrl");
        assertThat(count(fixture)).isZero();
        verify(gateway).request(any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rechecksLinkAfterTimeoutCommitBeforeReturningTurn(boolean dueDuringRenewal) throws Exception {
        var fixture = fixture(true);
        var key = UUID.randomUUID();
        accepted(post(fixture, key, audio), fixture, key);
        var turn = turnId(fixture);
        var expired = NOW.plusSeconds(21);
        doReturn(dueDuringRenewal ? NOW.plusSeconds(19) : expired).when(conversations).currentTime();
        var unlink = new TransactionTemplate(transactions);
        unlink.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        doAnswer(invocation -> {
            var result = invocation.callRealMethod();
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    unlink.executeWithoutResult(_ -> jdbc.update(
                            "DELETE FROM conversation_session_links WHERE conversation_id = ?", fixture.conversationId()));
                }
            });
            return result;
        }).doCallRealMethod().when(AopTestUtils.<ConversationTurnRepository>getUltimateTargetObject(turns))
                .findForUpdate(fixture.conversationId(), turn);

        var request = voiceUploadRequest(fixture, multipart(key, audio, "audio/webm", ""), csrf(fixture), false);
        var response = CookieRenewalGate.send(sessions, fixture.sessionId(), request.build(), _ -> {
            assertThat(state(fixture)).isEqualTo(dueDuringRenewal ? "PROCESSING" : "FAILED");
            doReturn(expired).when(conversations).currentTime();
        });
        error(response, 403, "CHILD_SESSION_REQUIRED");
        assertThat(response.body()).doesNotContain(turn.toString(), "AI_TIMEOUT");
        assertThat(state(fixture)).isEqualTo("FAILED");
        assertThat(turnError(fixture)).isEqualTo("AI_TIMEOUT");
        verify(gateway).request(any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"unlink", "close", "deleteSession", "closeAndDeleteSession"})
    void accessLossAfterCommitReplacesAcceptedBody(String change) throws Exception {
        var fixture = fixture(true);
        doAnswer(invocation -> {
            switch (change) {
                case "unlink" -> jdbc.update("DELETE FROM conversation_session_links WHERE conversation_id = ?", fixture.conversationId());
                case "close", "closeAndDeleteSession" -> {
                    jdbc.update("""
                            UPDATE conversations SET status = 'CLOSING', end_reason = 'MANUAL', end_requested_at = started_at
                            WHERE id = ?
                            """, fixture.conversationId());
                    // 같은 응답 대기 구간에 업무 문맥은 남기고 JDBC 세션만 삭제한다.
                    if (change.equals("closeAndDeleteSession")) {
                        sessions.deleteById(fixture.sessionId());
                    }
                }
                case "deleteSession" -> sessions.deleteById(fixture.sessionId());
                default -> throw new AssertionError(change);
            }
            return invocation.callRealMethod();
        }).when(gateway).request(any());

        var response = post(fixture, UUID.randomUUID(), audio);
        switch (change) {
            case "unlink" -> error(response, 403, "CHILD_SESSION_REQUIRED");
            case "close" -> error(response, 409, "CONVERSATION_CLOSING");
            case "deleteSession", "closeAndDeleteSession" -> error(response, 401, "AUTHENTICATION_REQUIRED");
            default -> throw new AssertionError(change);
        }
        assertThat(response.body()).doesNotContain("statusUrl", turnId(fixture).toString());
        assertThat(state(fixture)).isEqualTo("PROCESSING");
        verify(gateway).request(any());
    }

    @ParameterizedTest
    @CsvSource({"CLOSING, 202, 409, CONVERSATION_CLOSING, false", "ENDED, 200, 409, CONVERSATION_ENDED, false",
            "CLOSING, 202, 401, AUTHENTICATION_REQUIRED, true"})
    void rechecksTurnAfterCookieRenewalLookup(String closedStatus, int endStatus, int expectedStatus, String expectedCode,
                                            boolean deleteSession) throws Exception {
        var fixture = fixture(true);
        var contextId = jdbc.queryForObject("SELECT id FROM session_security WHERE account_id = ?", UUID.class, fixture.accountId());
        var key = UUID.randomUUID();
        var turn = acceptance.accept(new AuthenticatedSession(fixture.accountId(), contextId),
                fixture.childId(), fixture.conversationId(), key, audio);
        var turnId = turn.turn().turnId();
        var privateText = "응답 경합 검증용 발화";
        if ("ENDED".equals(closedStatus)) {
            var allowedText = new AllowedTextPolicy().select(TextVisibility.VISIBLE, true, true, privateText);
            results.succeed(turn.completionPermit().orElseThrow(), allowedText, null);
        }

        var endSession = linkedSession(fixture);
        var endCsrf = csrf(endSession);
        var csrf = csrf(fixture);
        Session persistent = sessions.findById(fixture.sessionId());
        persistent.setMaxInactiveInterval(Duration.ofSeconds(-1));
        var body = multipart(key, audio, "audio/webm", "");
        var normal = send(fixture, body, csrf, true);
        assertThat(normal.statusCode()).isEqualTo(endStatus);
        assertThat(normal.body()).contains(turnId.toString());
        if (endStatus == 200) {
            assertThat(normal.body()).contains(privateText);
        }
        assertThat(normal.headers().allValues("Set-Cookie")).anyMatch(value -> value.startsWith("JSESSIONID=")
                && value.contains("Max-Age=31536000"));

        var renewalLookup = new CountDownLatch(1);
        var releaseRenewal = new CountDownLatch(1);
        var renewalLookups = new AtomicInteger();
        doAnswer(invocation -> {
            var stored = invocation.callRealMethod();
            // 응답 검증 Tx의 조회와 구분해 쿠키 갱신 조회 결과를 돌려주기 직전에 일시 정지한다.
            if (!TransactionSynchronizationManager.isActualTransactionActive()) {
                renewalLookups.incrementAndGet();
                renewalLookup.countDown();
                awaitStage(releaseRenewal);
            }
            return stored;
        }).when(AopTestUtils.<AuthenticatedSessionService>getUltimateTargetObject(authentication))
                .requireCurrentStoredSession(fixture.sessionId(), new AuthenticatedSession(fixture.accountId(), contextId));

        try (var worker = Executors.newVirtualThreadPerTaskExecutor()) {
            var pending = worker.submit(() -> send(fixture, body, csrf, true));
            try {
                awaitStage(renewalLookup);
                var endPath = "/api/v1/children/%s/conversations/%s/end".formatted(fixture.childId(), fixture.conversationId());
                var ended = send(HttpRequest.newBuilder(uri(endPath)).timeout(Duration.ofSeconds(5))
                        .header("Cookie", endSession.cookie() + "; XSRF-TOKEN=" + endCsrf).header("X-XSRF-TOKEN", endCsrf)
                        .POST(HttpRequest.BodyPublishers.noBody()));
                assertThat(ended.statusCode()).as(ended.body()).isEqualTo(endStatus);
                assertThat(jdbc.queryForObject("SELECT status FROM conversations WHERE id = ?", String.class, fixture.conversationId()))
                        .isEqualTo(closedStatus);
                if (deleteSession) {
                    sessions.deleteById(fixture.sessionId());
                }
            }
            finally {
                releaseRenewal.countDown();
            }
            var blocked = pending.get(5, TimeUnit.SECONDS);
            error(blocked, expectedStatus, expectedCode);
            assertThat(JSON.readTree(blocked.body()).propertyNames()).containsExactly("error");
            assertThat(blocked.body()).doesNotContain(turnId.toString(), privateText);
            assertThat(blocked.headers().allValues("Set-Cookie")).noneMatch(value -> value.startsWith("JSESSIONID="));
        }
        assertThat(renewalLookups.get()).isEqualTo(1);
        assertThat(count(fixture)).isEqualTo(1);
        verifyNoInteractions(context, gateway);
    }

    @Test
    void rejectsMissingCsrfOwnershipAndUnlinkedSessionBeforeDecoding() throws Exception {
        var fixture = fixture(false);
        var payload = multipart(UUID.randomUUID(), audio, "audio/webm", "");
        error(send(fixture, payload, csrf(fixture), false), 403, "CSRF_INVALID");
        error(post(fixture, UUID.randomUUID(), audio), 403, "CHILD_SESSION_REQUIRED");
        var other = fixture(true);
        var borrowed = new Fixture(other.accountId(), fixture.childId(), fixture.conversationId(), other.sessionId(), other.cookie());
        error(post(borrowed, UUID.randomUUID(), audio), 404, "RESOURCE_NOT_FOUND");
        assertThat(count(fixture)).isZero();
        verifyNoInteractions(context, gateway);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"form-data", "form-data; name=\"\"", "attachment; name=\"button\"; filename=\"a.txt\""})
    void rejectsPartsDiscardedByTomcatAndAllowsRetry(String disposition) throws Exception {
        var fixture = fixture(true);
        var key = UUID.randomUUID();
        var token = csrf(fixture);
        var header = disposition == null ? "" : "Content-Disposition: " + disposition + "\r\n";
        var extra = "--" + BOUNDARY + "\r\n" + header + "Content-Type: text/plain\r\n\r\nclick\r\n";
        var valid = multipart(key, audio, "audio/webm", "");
        var first = new ByteArrayOutputStream();
        first.writeBytes(extra.getBytes(StandardCharsets.US_ASCII));
        first.writeBytes(valid);

        assertBodyValidationError(sendVoiceUpload(fixture, multipart(key, audio, "audio/webm", extra), token, false));
        assertBodyValidationError(sendVoiceUpload(fixture, first.toByteArray(), token, true));

        assertThat(count(fixture)).isZero();
        verifyNoInteractions(validator, turns, context, gateway);
        verify(uploads, timeout(5000).times(2)).release();
        assertUploadFilesCleaned();
        assertVoiceUploadAcceptedAndReplayed(fixture, key, token, valid, 4);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void acceptsTransportPaddingWithoutChangingAudioOrReplay(boolean chunked) throws Exception {
        var fixture = fixture(true);
        var key = UUID.randomUUID();
        var token = csrf(fixture);
        var bytes = paddedAudio(audio.length + 128);
        // 줄 시작이 아닌 음성 내부의 같은 문자열은 해시에 그대로 포함한다.
        var marker = "--" + BOUNDARY;
        var embedded = (marker + " \t\r\n").getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(embedded, 0, bytes, audio.length + 10, embedded.length);
        var plain = multipart(key, bytes, "audio/webm", "");
        var padded = new String(plain, StandardCharsets.ISO_8859_1)
                .replace(marker + "\r\n", marker + " \t\r\n")
                .replace(marker + "--\r\n", marker + "-- \t\r\n").getBytes(StandardCharsets.ISO_8859_1);
        var request = voiceUploadRequest(fixture, padded, token, chunked);
        if (chunked) {
            var chunks = IntStream.range(0, padded.length).mapToObj(i -> new byte[] {padded[i]}).toList();
            request.POST(HttpRequest.BodyPublishers.ofByteArrays(chunks));
        }

        var first = accepted(send(request), fixture, key);
        assertThat(accepted(sendVoiceUpload(fixture, plain, token, false), fixture, key)).isEqualTo(first);
        verify(validator).validate(bytes);
        verify(gateway).request(any());
        assertThat(count(fixture)).isOne();
        verify(uploads, timeout(5000).times(2)).release();
        assertUploadFilesCleaned();
    }

    @Test
    void rejectsPaddingBeforeClosingDashesAndDiscardedPaddedParts() throws Exception {
        var fixture = fixture(true);
        var key = UUID.randomUUID();
        var token = csrf(fixture);
        var marker = "--" + BOUNDARY;
        var invalid = new String(multipart(key, audio, "audio/webm", ""), StandardCharsets.ISO_8859_1)
                .replace(marker + "--", marker + " --").getBytes(StandardCharsets.ISO_8859_1);
        var extra = marker + "\t\r\nContent-Type: text/plain\r\n\r\nextra\r\n";

        assertBodyValidationError(sendVoiceUpload(fixture, invalid, token, true));
        assertBodyValidationError(sendVoiceUpload(fixture, multipart(key, audio, "audio/webm", extra), token, false));
        assertThat(count(fixture)).isZero();
        verifyNoInteractions(validator, context, gateway);
        verify(uploads, timeout(5000).times(2)).release();
        assertUploadFilesCleaned();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void ignoresInlineBoundaryMarkersInPreamble(boolean chunked) throws Exception {
        var fixture = fixture(true);
        var key = UUID.randomUUID();
        var token = csrf(fixture);
        var marker = "--" + BOUNDARY;
        var text = new String(multipart(key, audio, "audio/webm", ""), StandardCharsets.ISO_8859_1);
        // 줄 중간의 가짜 시작·종료 경계는 첫 파트를 열거나 본문을 끝내지 않는다.
        var inline = ("note " + marker + "\r\nContent-Disposition: form-data; name=\"extra\"\r\n\r\nvalue\r\n"
                + text).getBytes(StandardCharsets.ISO_8859_1);
        var padded = ("note " + marker + "--\r\n" + marker + " \t" + text.substring(marker.length()))
                .getBytes(StandardCharsets.ISO_8859_1);

        var first = accepted(sendVoiceUpload(fixture, inline, token, chunked), fixture, key);
        assertThat(accepted(sendVoiceUpload(fixture, padded, token, chunked), fixture, key)).isEqualTo(first);
        assertThat(count(fixture)).isOne();
        verify(validator).validate(audio);
        verify(gateway).request(any());
        verify(uploads, timeout(5000).times(2)).release();
        assertUploadFilesCleaned();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void checksOpeningAndClosingDelimiterLinesBeforeAcceptance(boolean chunked) throws Exception {
        var fixture = fixture(true);
        var key = UUID.randomUUID();
        var token = csrf(fixture);
        var text = new String(multipart(key, audio, "audio/webm", ""), StandardCharsets.ISO_8859_1);
        var end = text.substring(0, text.length() - 2);
        // 종료 줄이 파서의 마지막 읽기 버퍼보다 길어도 줄바꿈 앞의 문자는 epilogue가 아니다.
        var space = " \t".repeat(10_000);
        for (var invalid : List.of("prefix" + text, end + "oops\r\n", end + space + "x", end + "\r")) {
            assertBodyValidationError(sendVoiceUpload(fixture, invalid.getBytes(StandardCharsets.ISO_8859_1), token, chunked));
        }
        assertThat(count(fixture)).isZero();
        verifyNoInteractions(validator, context, gateway);
        var valid = ("preamble\r\n" + end + space + "\r\nepilogue").getBytes(StandardCharsets.ISO_8859_1);
        accepted(sendVoiceUpload(fixture, valid, token, chunked), fixture, key);
        accepted(sendVoiceUpload(fixture, (end + "\t").getBytes(StandardCharsets.ISO_8859_1), token, chunked), fixture, key);
        verify(gateway).request(any());
        verify(uploads, timeout(5000).times(6)).release();
        assertUploadFilesCleaned();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rejectsNestedMixedPartsFlattenedByTomcat(boolean chunked) throws Exception {
        var fixture = fixture(true);
        var key = UUID.randomUUID();
        var token = csrf(fixture);
        // Tomcat은 같은 길이의 내부 경계를 만나면 바깥 헤더를 버리고 내부 파일을 audio로 반환한다.
        var inner = "n".repeat(BOUNDARY.length());
        var file = "--" + inner + "\r\nContent-Disposition: " + AUDIO_DISPOSITION
                + "\r\nContent-Type: audio/webm\r\n\r\n" + new String(audio, StandardCharsets.ISO_8859_1) + "\r\n";
        var extra = "--" + inner + "\r\nContent-Disposition: form-data; name=\"extra\"\r\n\r\nother\r\n";
        var withLength = file.replace("Content-Type: audio/webm", "Content-Length: 18000000\r\nContent-Type: audio/webm");
        for (var payload : List.of(file, file + extra, withLength)) {
            var nested = (payload + "--" + inner + "--\r\n").getBytes(StandardCharsets.ISO_8859_1);
            var body = multipart(key.toString(), nested, "multipart/mixed; boundary=" + inner, "",
                    KEY_DISPOSITION, "form-data; name=\"audio\"", "");
            assertBodyValidationError(sendVoiceUpload(fixture, body, token, chunked));
        }
        assertThat(count(fixture)).isZero();
        verifyNoInteractions(validator, context, gateway);
        verify(uploads, timeout(5000).times(3)).release();
        assertUploadFilesCleaned();
    }

    @Test
    void ignoresBoundaryTextInsideAudioAndAfterClosingDelimiter() throws Exception {
        var fixture = fixture(true);
        var key = UUID.randomUUID();
        var marker = ("--" + BOUNDARY + "\r\n").getBytes(StandardCharsets.US_ASCII);
        // Void의 내부 문자열은 줄 시작에 없고, 종료 경계 뒤의 문자열은 epilogue다.
        var bytes = paddedAudio(audio.length + 128);
        System.arraycopy(marker, 0, bytes, audio.length + 10, marker.length);
        var body = new ByteArrayOutputStream();
        body.writeBytes("preamble\r\n".getBytes(StandardCharsets.US_ASCII));
        body.writeBytes(multipart(key, bytes, "audio/webm", ""));
        body.writeBytes(marker);

        // 경계와 종료 기호가 여러 HTTP 청크로 나뉘어도 파트 수는 같다.
        var payload = body.toByteArray();
        var chunks = IntStream.range(0, payload.length).mapToObj(i -> new byte[] {payload[i]}).toList();
        var request = voiceUploadRequest(fixture, payload, csrf(fixture), true)
                .POST(HttpRequest.BodyPublishers.ofByteArrays(chunks));
        accepted(send(request), fixture, key);
        verify(gateway).request(any());
    }

    @Test
    void rejectsExtraPartsInvalidPayloadAndOverLimitFileWithoutAcceptance() throws Exception {
        var fixture = fixture(true);
        var csrf = csrf(fixture);
        var extra = "--" + BOUNDARY + "\r\nContent-Disposition: form-data; name=\"other\"\r\n\r\nextra\r\n";
        var complete = multipart(UUID.randomUUID(), audio, "audio/webm", "");
        int closingBoundaryLength = ("--" + BOUNDARY + "--\r\n").length();
        error(send(fixture, Arrays.copyOf(complete, complete.length - closingBoundaryLength), csrf, true), 400, "VALIDATION_FAILED");
        assertBodyValidationError(send(fixture, complete, csrf, true, MediaType.MULTIPART_FORM_DATA_VALUE));
        error(send(fixture, multipart("not-a-uuid", audio, "audio/webm", ""), csrf, true), 400, "VALIDATION_FAILED");
        error(send(fixture, multipart(UUID.randomUUID(), audio, "audio/webm", extra), csrf, true), 400, "VALIDATION_FAILED");
        error(send(fixture, multipart(UUID.randomUUID(), audio, "audio/ogg", ""), csrf, true), 415, "AUDIO_FORMAT_UNSUPPORTED");
        error(post(fixture, UUID.randomUUID(), new byte[] {0, 1, 2}), 415, "AUDIO_FORMAT_UNSUPPORTED");
        error(post(fixture, UUID.randomUUID(), new byte[VoiceAudioValidator.MAX_BYTES + 1]), 413, "AUDIO_TOO_LARGE");
        assertUploadFilesCleaned();
        verify(uploads, timeout(5000).times(7)).release();
        assertThat(count(fixture)).isZero();
        verifyNoInteractions(context, gateway);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "clientRequestId|form-data; name=\" clientRequestId\"|",
            "audio||form-data; name=\"audio \"; filename=\"t.webm\"",
            "clientRequestId|form-data-more; name=\"clientRequestId\"|",
            "audio||form-data-more; name=\"audio\"; filename=\"t.webm\"",
            "clientRequestId|form-data; name = \"clientRequestId\"|",
            "audio||form-data; name = \"audio\"; filename=\"t.webm\"",
            "audio||form-data; name=\"audio\"; filename =t.webm",
            "clientRequestId||form-data; name=\"clientRequestId\"; filename=\"t.webm\"",
            "clientRequestId|form-data; name=\"other\"|",
            "audio||form-data; name=\"other\"; filename=\"t.webm\"",
            "clientRequestId|form-data; name=\"clientRequestId\"; filename=\"key.txt\"|",
            "audio||form-data; name=\"audio\""
    })
    void rejectsInvalidPartDispositionsBeforeReadingAudioAndAllowsRetry(String field, String keyDisposition,
            String audioDisposition) throws Exception {
        var fixture = fixture(true);
        var key = UUID.randomUUID();
        var token = csrf(fixture);
        var invalid = multipartWithDispositions(key, keyDisposition, audioDisposition);

        var rejected = send(fixture, invalid, token, true);

        error(rejected, 400, "VALIDATION_FAILED");
        var fields = JSON.readTree(rejected.body()).path("error").path("fields");
        assertThat(fields.size()).isEqualTo(1);
        assertThat(fields.path(0).path("field").stringValue()).isEqualTo(field);
        assertThat(count(fixture)).isZero();
        verifyNoInteractions(validator, context, gateway);
        verify(uploads).acquire();
        verify(uploads, timeout(5000)).release();
        assertUploadFilesCleaned();

        accepted(send(fixture, multipart(key, audio, "audio/webm", ""), token, true), fixture, key);
        assertThat(count(fixture)).isOne();
        verify(gateway).request(any());
        verify(uploads, timeout(5000).times(2)).release();
        assertUploadFilesCleaned();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "clientRequestId|form-data; name=\"other\"|false",
            "clientRequestId|form-data; name=\"other\"|true",
            "clientRequestId|form-data; name=\"clientRequestId\"; filename=\"key.txt\"|false",
            "clientRequestId|form-data; name=\"clientRequestId\"; filename=\"key.txt\"|true",
            "audio|form-data; name=\"other\"; filename=\"test.webm\"|false",
            "audio|form-data; name=\"other\"; filename=\"test.webm\"|true",
            "audio|form-data; name=\"audio\"|false",
            "audio|form-data; name=\"audio\"|true",
            "audio|form-data; name=\"audio\"; filename=\"other.webm\"|false",
            "audio|form-data; name=\"audio\"; filename=\"other.webm\"|true"
    })
    void rejectsConflictingDispositionsInEitherOrderAndAllowsRetry(String field, String conflicting, boolean conflictFirst)
            throws Exception {
        var normal = "clientRequestId".equals(field) ? KEY_DISPOSITION : AUDIO_DISPOSITION;
        var nextHeader = "\r\ncOnTeNt-DiSpOsItIoN: ";
        var dispositions = conflictFirst ? conflicting + nextHeader + normal : normal + nextHeader + conflicting;
        assertInvalidDispositionAndRetry(field, dispositions);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "clientRequestId|form-data; name=other; NaMe=clientRequestId",
            "clientRequestId|form-data; name=clientRequestId; NaMe=other",
            "clientRequestId|form-data; name=clientRequestId; NAME=clientRequestId",
            "audio|form-data; name=other; NaMe=audio; filename=test.webm",
            "audio|form-data; name=audio; NaMe=other; filename=test.webm",
            "audio|form-data; name=audio; NAME=audio; filename=test.webm",
            "audio|form-data; name=audio; filename=first.webm; FILENAME=second.webm",
            "audio|form-data; name=audio; filename=second.webm; FILENAME=first.webm",
            "audio|form-data; name=audio; filename=first.webm; FILENAME=first.webm",
            "audio|form-data; name=audio; filename=first.webm; FILENAME*=UTF-8''second.webm",
            "audio|form-data; name=audio; filename*=UTF-8''second.webm; FILENAME=first.webm",
            "audio|form-data; name=audio; filename*=UTF-8''first.webm; FILENAME*=UTF-8''first.webm",
            "clientRequestId|form-data; name=clientRequestId; filename*=UTF-8''key.txt"
    })
    void rejectsRepeatedDispositionParametersAndAllowsRetry(String field, String disposition) throws Exception {
        assertInvalidDispositionAndRetry(field, disposition);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "clientRequestId|" + KEY_DISPOSITION + "; ext=\"bad",
            "clientRequestId|" + KEY_DISPOSITION + UNCLOSED_PARAMETER,
            "audio|form-data; name=\"audio\"; filename=\"t.webm",
            "audio|form-data; name=audio; filename=",
            "audio|form-data; name=audio; filename*=",
            "audio|form-data; name=audio; filename=bad value",
            "audio|form-data; name=audio; filename=\"x\"junk",
            "audio|" + AUDIO_DISPOSITION + "; ext=\"bad",
            "audio|" + AUDIO_DISPOSITION + "; ext=\"bad\\",
            "audio|" + AUDIO_DISPOSITION + "; =x",
            "audio|" + AUDIO_DISPOSITION + "; bad key=x",
            "audio|" + AUDIO_DISPOSITION + "; ext=",
            "audio|" + AUDIO_DISPOSITION + "; ext='a/b'"
    })
    void rejectsMalformedDispositionParametersAndAllowsRetry(String field, String disposition) throws Exception {
        assertInvalidDispositionAndRetry(field, disposition);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "clientRequestId|form-data; name=clientRequestId; name*=UTF-8''other",
            "audio|form-data; name=audio; name*=UTF-8''other; filename=test.webm"
    })
    void rejectsExtendedPartNameWhenContainerSelectsAnotherField(String field, String disposition) throws Exception {
        assertInvalidDispositionAndRetry(field, disposition);
    }

    private void assertInvalidDispositionAndRetry(String field, String disposition) throws Exception {
        var fixture = fixture(true);
        var key = UUID.randomUUID();
        var token = csrf(fixture);
        var filesAtRelease = uploadFilesAtSlotRelease();
        boolean keyPart = "clientRequestId".equals(field);
        var invalid = keyPart ? multipartWithDispositions(key, disposition, null)
                : multipartWithDispositions(key, null, disposition);

        var rejected = send(fixture, invalid, token, true);

        error(rejected, 400, "VALIDATION_FAILED");
        var fields = JSON.readTree(rejected.body()).path("error").path("fields");
        assertThat(fields.size()).isEqualTo(1);
        assertThat(fields.path(0).path("field").stringValue()).isEqualTo(field);
        assertThat(count(fixture)).isZero();
        verifyNoInteractions(validator, turns, context, gateway);
        assertThat(filesAtRelease.get(5, TimeUnit.SECONDS)).isZero();
        verify(uploads).acquire();
        verify(uploads).release();

        assertVoiceUploadAcceptedAndReplayed(fixture, key, token, multipart(key, audio, "audio/webm", ""), 3);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "FoRm-DaTa; name=\"clientRequestId\"|FoRm-DaTa; name=\"audio\"; filename=\"t.webm\"",
            "form-data \t; \tname=\"clientRequestId\"|form-data\t ;\t name=\"audio\" \t;\tfilename=\"t.webm\"",
            "|form-data; filename=\"t.webm\"; name=\"audio\"",
            "|form-data; name=\"audio\"; filename=\"\"",
            "|form-data; name=\"audio\"; filename=\"녹음.webm\"",
            "|form-data; name=\"audio\"; filename=\"clip; name=demo.webm\"",
            "|form-data; name=\"audio\"; filename=\"clip = demo.webm\"",
            "|form-data; name=\"audio\"; filename=\"clip\\\"; name=demo\\\\take.webm\"",
            "|form-data; name=\"audio\"; filename*=UTF-8''clip%3Btake.webm",
            "form-data; name*=UTF-8''other; name=clientRequestId|",
            "|form-data; name*=UTF-8''other; name=audio; filename=test.webm"
    })
    void acceptsEquivalentFormDataDispositions(String keyDisposition, String audioDisposition) throws Exception {
        var fixture = fixture(true);
        var key = UUID.randomUUID();
        var body = multipartWithDispositions(key, keyDisposition, audioDisposition);

        accepted(send(fixture, body, csrf(fixture), true), fixture, key);

        verify(gateway).request(any());
        verify(uploads, timeout(5000)).release();
        assertUploadFilesCleaned();
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"text/plain", "TeXt/PLAIN; charset=UTF-8", "text/plain; charset=\"US-ASCII\""})
    void acceptsVoiceTurnWithAnOptionalPlainTextKeyPart(String type) throws Exception {
        var fixture = fixture(true);
        var key = UUID.randomUUID();
        var body = type == null ? multipartWithKeyContentTypes(key) : multipartWithKeyContentTypes(key, type);

        accepted(send(fixture, body, csrf(fixture), true), fixture, key);

        verify(gateway).request(any());
        verify(uploads, timeout(5000)).release();
        assertUploadFilesCleaned();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "text/plain" + UNCLOSED_PARAMETER + "|", "text/plain" + THREE_BACKSLASHES + "|", "text/plain; ext='a/b'|",
            "text/plain; charset=UTF-16LE|", "text/plain; charset=ISO-8859-1|", "text/plain; charset=UTF-32BE|",
            "text/plain; charset='UTF-8'|", "text/plain; charset='US-ASCII'|",
            "text/plain; charset =UTF-8|", "text/plain; charset= US-ASCII|",
            "application/json|", "application/octet-stream|", "text/*|", "text/plain; charset=|",
            "text/plain, application/json|", "''|", "text/plain|application/json", "text/plain|TeXt/PLAIN",
            "text/plain|multipart/mixed"
    })
    void rejectsInvalidKeyPartContentTypeBeforeReadingAudioAndAllowsRetry(String type, String secondType) throws Exception {
        var fixture = fixture(true);
        var key = UUID.randomUUID();
        var token = csrf(fixture);
        var filesAtRelease = uploadFilesAtSlotRelease();
        var invalid = secondType == null ? multipartWithKeyContentTypes(key, type)
                : multipartWithKeyContentTypes(key, type, secondType);

        var rejected = send(fixture, invalid, token, true);

        error(rejected, 400, "VALIDATION_FAILED");
        var fields = JSON.readTree(rejected.body()).path("error").path("fields");
        assertThat(fields.size()).isEqualTo(1);
        assertThat(fields.path(0).path("field").stringValue()).isEqualTo("clientRequestId");
        verifyNoInteractions(validator, turns, context, gateway);
        assertThat(count(fixture)).isZero();
        assertThat(filesAtRelease.get(5, TimeUnit.SECONDS)).isZero();
        verify(uploads).acquire();
        verify(uploads, timeout(5000)).release();
        assertUploadFilesCleaned();

        assertVoiceUploadAcceptedAndReplayed(fixture, key, token, multipartWithKeyContentTypes(key, "text/plain"), 3);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {CONFLICTING_AUDIO_TYPES, "audio/ogg\r\ncontent-type: audio/webm",
            "audio/webm\r\nContent-Type: multipart/mixed",
            "audio/webm; codecs=vorbis", "audio/webm; codecs=\"opus,vorbis\"", "audio/webm; codecs=\"\"",
            "audio/webm; codecs =opus", "audio/webm; codecs= opus",
            "audio/webm; codecs=\"opus\\\"", "audio/webm" + THREE_BACKSLASHES, "audio/webm; ext='a/b'"})
    void rejectsInvalidAudioContentTypeBeforeDecodingAndAllowsRetry(String type) throws Exception {
        var fixture = fixture(true);
        var key = UUID.randomUUID();
        var token = csrf(fixture);
        var filesAtRelease = uploadFilesAtSlotRelease();

        var rejected = send(fixture, multipart(key, audio, type, ""), token, true);

        error(rejected, 415, "AUDIO_FORMAT_UNSUPPORTED");
        var fields = JSON.readTree(rejected.body()).path("error").path("fields");
        assertThat(fields.isArray()).isTrue();
        assertThat(fields.size()).isZero();
        verify(validator).readBounded(any());
        verify(validator, never()).validate(any(byte[].class));
        verify(turns, never()).insertProcessing(any(), any(), any(), anyString(), anyInt(), any(), any());
        verifyNoInteractions(context, gateway);
        assertThat(count(fixture)).isZero();
        assertThat(filesAtRelease.get(5, TimeUnit.SECONDS)).isZero();
        verify(uploads).acquire();
        verify(uploads, timeout(5000)).release();
        assertUploadFilesCleaned();

        assertVoiceUploadAcceptedAndReplayed(fixture, key, token, multipart(key, audio, "audio/webm", ""), 3);
    }

    @ParameterizedTest
    @ValueSource(strings = {"audio/webm", "Audio/WebM; codecs=opus", "audio/webm; CODECS=\"opus\"", "audio/webm; codecs=\"o\\pus\""})
    void acceptsSingleWebmAudioContentType(String type) throws Exception {
        var fixture = fixture(true);
        var key = UUID.randomUUID();

        accepted(send(fixture, multipart(key, audio, type, ""), csrf(fixture), true), fixture, key);

        assertThat(count(fixture)).isOne();
        verify(validator).validate(audio);
        verify(gateway).request(any());
        verify(uploads, timeout(5000)).release();
        assertUploadFilesCleaned();
    }

    @Test
    void deletesPartsBeforeReleasingSlotWhenSpringRejectsPartHeader() throws Exception {
        var fixture = fixture(true);
        var key = UUID.randomUUID();
        var csrf = csrf(fixture);
        var body = multipart(key.toString(), audio, "audio/webm", "", "; broken");
        var filesAtRelease = uploadFilesAtSlotRelease();

        assertBodyValidationError(send(fixture, body, csrf, true));
        assertThat(filesAtRelease.get(5, TimeUnit.SECONDS)).isZero();
        verify(uploads).release();
        assertThat(count(fixture)).isZero();
        verifyNoInteractions(validator, context, gateway);
        assertUploadFilesCleaned();

        accepted(post(fixture, key, audio), fixture, key);
        verify(uploads, timeout(5000).times(2)).release();
        assertUploadFilesCleaned();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void ignoresPartContentLengthAndChecksActualAudioSize(boolean chunked) throws Exception {
        var fixture = fixture(true);
        var key = UUID.randomUUID();
        var token = csrf(fixture);
        // 파트별 길이 선언과 무관하게 실제 음성 바이트에만 파일 한도를 적용한다.
        var oversized = multipart(key.toString(), new byte[VoiceAudioValidator.MAX_BYTES + 1], "audio/webm", "",
                "\r\nContent-Length: 1");
        error(sendVoiceUpload(fixture, oversized, token, chunked), 413, "AUDIO_TOO_LARGE");
        assertThat(count(fixture)).isZero();
        verifyNoInteractions(validator, context, gateway);
        verify(uploads, timeout(5000)).release();
        assertUploadFilesCleaned();

        var claim = "\r\ncOnTeNt-LeNgTh: " + (VoiceAudioValidator.MAX_BYTES + 1);
        var keyClaim = multipartWithDispositions(key, KEY_DISPOSITION + claim, null);
        var audioClaim = multipartWithDispositions(key, null, AUDIO_DISPOSITION + claim);
        var first = accepted(sendVoiceUpload(fixture, keyClaim, token, chunked), fixture, key);
        assertThat(accepted(sendVoiceUpload(fixture, audioClaim, token, chunked), fixture, key)).isEqualTo(first);
        assertThat(count(fixture)).isOne();
        verify(validator).validate(audio);
        verify(gateway).request(any());
        verify(uploads, timeout(5000).times(3)).release();
        assertUploadFilesCleaned();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void distinguishesPartHeaderLimitFromAudioAndRequestSize(boolean chunked) throws Exception {
        var fixture = fixture(true);
        var key = UUID.randomUUID();
        var token = csrf(fixture);
        // 헤더 종료 CRLF까지 포함해 Tomcat 파트별 기본 한도인 512바이트에 맞춘다.
        var keyHeader = KEY_DISPOSITION + "\r\nContent-Length: 99999999\r\nX-Note: ";
        var audioHeader = AUDIO_DISPOSITION + "\r\nX-Note: ";
        int available = 512 - "Content-Disposition: \r\n\r\n".length();
        var keyLimit = keyHeader + "k".repeat(available - keyHeader.length());
        var audioLimit = audioHeader + "a".repeat(available - audioHeader.length() - "Content-Type: audio/webm\r\n".length());

        var oversizedKey = multipartWithDispositions(key, keyLimit + "k", null);
        var oversizedAudio = multipartWithDispositions(key, null, audioLimit + "a");
        assertBodyValidationError(sendVoiceUpload(fixture, oversizedKey, token, chunked));
        assertBodyValidationError(sendVoiceUpload(fixture, oversizedAudio, token, chunked));
        assertThat(count(fixture)).isZero();
        verifyNoInteractions(validator, turns, context, gateway);
        verify(uploads, timeout(5000).times(2)).release();
        assertUploadFilesCleaned();

        accepted(sendVoiceUpload(fixture, multipartWithDispositions(key, keyLimit, audioLimit), token, chunked), fixture, key);
        verify(gateway).request(any());
        verify(uploads, timeout(5000).times(3)).release();
        assertUploadFilesCleaned();
    }

    @ParameterizedTest
    @ValueSource(ints = {2, 10})
    void rejectsOversizedFormFieldAsInvalidStructure(int sizeMebibytes) throws Exception {
        var fixture = fixture(true);
        // 폼 합계 제한과 더 큰 개별 파트 제한 모두 UUID 필드에서는 구조 오류다.
        var body = multipart("k".repeat(sizeMebibytes * 1024 * 1024 + 1), audio, "audio/webm", "");
        assertBodyValidationError(sendVoiceUpload(fixture, body, csrf(fixture), true));
        assertThat(count(fixture)).isZero();
        verifyNoInteractions(validator, context, gateway);
        verify(uploads, timeout(5000)).release();
        assertUploadFilesCleaned();
    }

    @ParameterizedTest
    @ValueSource(ints = {48, 49})
    void rejectsBothFiftyAndFiftyOnePartsAsInvalidStructure(int extraPartCount) throws Exception {
        var fixture = fixture(true);
        var extra = new StringBuilder();
        for (int index = 0; index < extraPartCount; index++) {
            extra.append("--").append(BOUNDARY).append("\r\nContent-Disposition: form-data; name=\"extra")
                    .append(index).append("\"\r\n\r\nx\r\n");
        }
        var body = multipart(UUID.randomUUID(), audio, "audio/webm", extra.toString());

        assertBodyValidationError(send(fixture, body, csrf(fixture), true));

        verify(uploads, timeout(5000)).release();
        assertUploadFilesCleaned();
        assertThat(count(fixture)).isZero();
        verifyNoInteractions(validator, context, gateway);
    }

    @ParameterizedTest
    @CsvSource({"false, 0", "false, 1", "true, 0", "true, 1"})
    void checksElevenMebibyteRequestLimitWithEveryPartUnderFileLimit(boolean chunked, int excessBytes) throws Exception {
        var fixture = fixture(true);
        var key = UUID.randomUUID();
        int requestSize = 11 * 1024 * 1024 + excessBytes;
        var audioBytes = new byte[VoiceAudioValidator.MAX_BYTES - 1];
        var extraHeader = "--" + BOUNDARY + "\r\nContent-Disposition: form-data; name=\"extra\"\r\n\r\n";
        // 종료 경계 뒤의 선택적 CRLF를 빼서 파서가 읽는 경계까지의 크기를 맞춘다.
        int trailingCrlfLength = "\r\n".length();
        int overhead = multipart(key, new byte[0], "audio/webm", extraHeader + "\r\n").length - trailingCrlfLength;
        var extra = extraHeader + "x".repeat(requestSize - audioBytes.length - overhead) + "\r\n";
        var complete = multipart(key, audioBytes, "audio/webm", extra);
        var body = Arrays.copyOf(complete, complete.length - trailingCrlfLength);
        assertThat(body).hasSize(requestSize);

        var response = sendVoiceUpload(fixture, body, csrf(fixture), chunked);

        if (excessBytes == 0) {
            // 세 번째 파트로 전체 크기를 맞췄으므로 한도 이내에서는 구조 오류가 반환된다.
            assertBodyValidationError(response);
        }
        else {
            error(response, 413, "AUDIO_TOO_LARGE");
        }
        if (chunked || excessBytes == 0) {
            verify(uploads, timeout(5000)).release();
        }
        else {
            verifyNoInteractions(uploads);
        }
        assertUploadFilesCleaned();
        assertThat(count(fixture)).isZero();
        verifyNoInteractions(validator, context, gateway);
    }

    @ParameterizedTest
    @CsvSource({"false, 0", "false, 1", "true, 0", "true, 1"})
    void countsPreambleAndTransportPaddingTowardChunkedRequestLimit(boolean preamble, int excessBytes) throws Exception {
        var fixture = fixture(true);
        var key = UUID.randomUUID();
        var token = csrf(fixture);
        var body = multipart(key, audio, "audio/webm", "");
        int offset = preamble ? 0 : ("--" + BOUNDARY).length();
        var padded = new byte[11 * 1024 * 1024 + excessBytes];
        int resume = padded.length - body.length + offset;
        System.arraycopy(body, 0, padded, 0, offset);
        Arrays.fill(padded, offset, resume, (byte) ' ');
        if (preamble) {
            padded[resume - 2] = '\r';
            padded[resume - 1] = '\n';
        }
        System.arraycopy(body, offset, padded, resume, body.length - offset);

        var response = sendVoiceUpload(fixture, padded, token, true);
        if (excessBytes == 0) {
            accepted(response, fixture, key);
            verify(validator).validate(audio);
            verify(gateway).request(any());
        }
        else {
            error(response, 413, "AUDIO_TOO_LARGE");
            assertThat(count(fixture)).isZero();
            verifyNoInteractions(validator, context, gateway);
        }
        verify(uploads, timeout(5000)).release();
        assertUploadFilesCleaned();
    }

    @ParameterizedTest
    @CsvSource({"false, -1", "false, 0", "false, 1", "true, -1", "true, 0", "true, 1"})
    void checksElevenMebibyteRequestLimitIncludingMultipartEpilogue(boolean chunked, int excessBytes) throws Exception {
        var fixture = fixture(true);
        var key = UUID.randomUUID();
        var multipart = multipart(key, paddedAudio(VoiceAudioValidator.MAX_BYTES), "audio/webm", "");
        var body = Arrays.copyOf(multipart, 11 * 1024 * 1024 + excessBytes);
        // 닫는 경계 뒤를 채워 파일 한도와 전체 요청 한도를 독립적으로 검사한다.
        Arrays.fill(body, multipart.length, body.length, (byte) 'x');

        var response = sendVoiceUpload(fixture, body, csrf(fixture), chunked);

        if (excessBytes > 0) {
            error(response, 413, "AUDIO_TOO_LARGE");
            assertThat(count(fixture)).isZero();
            verifyNoInteractions(validator, turns, context, gateway);
        }
        else {
            accepted(response, fixture, key);
            assertThat(count(fixture)).isOne();
            verify(gateway).request(any());
        }
        if (chunked || excessBytes <= 0) {
            verify(uploads, timeout(5000)).release();
        }
        else {
            verifyNoInteractions(uploads);
        }
        assertUploadFilesCleaned();
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void multipartStorageFailureReturns500AndSameUploadSucceedsAfterRestoration(CapturedOutput output) throws Exception {
        var fixture = fixture(true);
        var key = UUID.randomUUID();
        var token = csrf(fixture);
        var body = multipart(key, audio, "audio/webm", "");
        var directory = uploadRoot.resolve("multipart");
        var backup = uploadRoot.resolve("multipart-backup");
        Files.move(directory, backup);
        try {
            Files.createFile(directory);
            var response = send(fixture, body, token, true);
            error(response, 500, "INTERNAL_ERROR");
            assertThat(response.body()).doesNotContain(directory.toString(), "test.webm", "TEMP_STORAGE_FAILED");
            assertThat(output.getAll()).doesNotContain(directory.toString(), "test.webm");
            assertThat(count(fixture)).isZero();
            assertThat(backup).isEmptyDirectory();
            assertThat(uploadRoot.resolve("decoder")).isEmptyDirectory();
            verify(uploads, timeout(5000)).release();
            verifyNoInteractions(validator, context, gateway);
        }
        finally {
            Files.deleteIfExists(directory);
            Files.move(backup, directory);
        }

        accepted(send(fixture, body, token, true), fixture, key);
        verify(uploads, timeout(5000).times(2)).release();
        assertUploadFilesCleaned();
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 4})
    void acceptsWebmDocTypeWithTrailingZeros(int padding) throws Exception {
        var fixture = fixture(true);
        var key = UUID.randomUUID();
        var bytes = audioWithDocType("webm" + "\0".repeat(padding));

        accepted(post(fixture, key, bytes), fixture, key);

        assertThat(count(fixture)).isOne();
        verify(validator).validate(bytes);
        verify(gateway).request(any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"matroska", "webmX", "webm\0X", "web"})
    void rejectsOtherDocTypesBeforeAcceptance(String docType) throws Exception {
        var fixture = fixture(true);
        error(post(fixture, UUID.randomUUID(), audioWithDocType(docType)), 415, "AUDIO_FORMAT_UNSUPPORTED");
        assertThat(count(fixture)).isZero();
        verifyNoInteractions(context, gateway);
    }

    /** FFmpeg 샘플에서 DocType과 이를 포함한 EBML 헤더의 1바이트 길이를 함께 갱신한다. */
    private static byte[] audioWithDocType(String docType) {
        int start = new String(audio, StandardCharsets.ISO_8859_1).indexOf("webm");
        assertThat(start).isGreaterThan(5);
        assertThat(audio[start - 1]).isEqualTo((byte) 0x84);
        assertThat(audio[4] & 0x80).isEqualTo(0x80);
        int delta = docType.length() - 4;
        return ByteBuffer.allocate(audio.length + delta)
                .put(audio, 0, start - 1).put((byte) (0x80 | docType.length()))
                .put(docType.getBytes(StandardCharsets.US_ASCII))
                .put(audio, start + 4, audio.length - start - 4)
                .put(4, (byte) (audio[4] + delta)).array();
    }

    @Test
    void rejectsWebmWithOpusAndVp8BeforeAcceptance(@TempDir Path directory) throws Exception {
        var mixed = encodeWebm(directory.resolve("audio-video-fixture.webm"), "0.15",
                "-f", "lavfi", "-i", "color=c=black:s=32x32:r=10", "-map", "0:a", "-map", "1:v", "-c:v", "libvpx");
        var fixture = fixture(true);
        var key = UUID.randomUUID();
        var parts = multipart(key, mixed, "audio/webm", "");

        error(send(fixture, parts, csrf(fixture), true), 415, "AUDIO_FORMAT_UNSUPPORTED");

        assertThat(count(fixture)).isZero();
        verifyNoInteractions(context, gateway);
        verify(uploads, timeout(5000)).release();
        assertUploadFilesCleaned();
    }

    @ParameterizedTest
    @CsvSource({"0, 403, CSRF_INVALID", "1, 413, AUDIO_TOO_LARGE"})
    void checksDeclaredMultipartRequestSizeBeforeCsrf(int extraBytes, int status, String code) throws Exception {
        var fixture = fixture(true);
        var accesses = multipartRequests.watchRequest(fixture.path());
        var token = csrf(fixture);
        int length = 11 * 1024 * 1024 + extraBytes;
        error(send(fixture, new byte[length], token, false), status, code);

        assertVoiceUploadUnread(fixture, accesses);
    }

    @ParameterizedTest
    @ValueSource(strings = {"text", "button"})
    void rejectsNonAudioTurnSubmission(String field) throws Exception {
        var fixture = fixture(true);
        var token = csrf(fixture);
        var parts = multipartRequests.watch(fixture.path());
        var body = "{\"clientRequestId\":\"%s\",\"%s\":\"값\"}".formatted(UUID.randomUUID(), field)
                .getBytes(StandardCharsets.UTF_8);
        error(send(fixture, body, token, true, MediaType.APPLICATION_JSON_VALUE), 415, "AUDIO_FORMAT_UNSUPPORTED");

        // 요청 형식과 CSRF 오류가 겹치면 형식을 먼저 판정한다.
        var response = send(fixture, body, token, false, MediaType.APPLICATION_JSON_VALUE);
        error(response, 415, "AUDIO_FORMAT_UNSUPPORTED");
        var detail = JSON.readTree(response.body()).path("error");
        assertThat(detail.propertyNames()).containsExactlyInAnyOrder("code", "message", "requestId", "fields");
        assertThat(detail.path("requestId").stringValue()).isEqualTo(response.headers().firstValue("X-Request-ID").orElseThrow());
        assertThat(detail.path("fields").isArray()).isTrue();
        assertThat(detail.path("fields").size()).isZero();
        assertThat(parts.get()).isZero();
        assertThat(count(fixture)).isZero();
        verifyNoInteractions(uploads, validator, context, gateway);
    }

    @ParameterizedTest
    @EnumSource(value = VoiceValidationException.Reason.class,
            names = {"PROCESS_UNAVAILABLE", "PROCESS_TIMEOUT", "TEMP_STORAGE_FAILED"})
    void decoderEnvironmentFailureUsesTheCommonErrorWithoutAcceptance(VoiceValidationException.Reason reason) throws Exception {
        var fixture = fixture(true);
        doThrow(new VoiceValidationException(reason)).when(validator).validate(any(byte[].class));

        var response = post(fixture, UUID.randomUUID(), audio);

        error(response, 500, "INTERNAL_ERROR");
        assertThat(JSON.readTree(response.body()).path("error").path("message").stringValue())
                .isEqualTo("요청을 처리할 수 없습니다. 잠시 후 다시 시도해 주세요.");
        assertThat(response.body()).doesNotContain(reason.name());
        assertThat(count(fixture)).isZero();
        verifyNoInteractions(context, gateway);
    }

    @ParameterizedTest
    @CsvSource({
            "INVALID, false, 415, AUDIO_FORMAT_UNSUPPORTED", "TOO_LONG, false, 400, VALIDATION_FAILED",
            "VALID, true, 500, INTERNAL_ERROR", "INVALID, true, 500, INTERNAL_ERROR", "TOO_LONG, true, 500, INTERNAL_ERROR"
    })
    @ExtendWith(OutputCaptureExtension.class)
    void decoderCleanupFailureTakesPrecedenceWithoutExposingUpload(DecodeOutcome outcome, boolean failDeletion,
            int status, String code, CapturedOutput output, @TempDir Path scratch) throws Exception {
        var fixture = fixture(true);
        var key = UUID.randomUUID();
        var marker = "scrum87-private-audio-fixture";
        var markerBytes = marker.getBytes(StandardCharsets.US_ASCII);
        var markedAudio = Arrays.copyOf(audio, audio.length + 2 + markerBytes.length);
        ByteBuffer.wrap(markedAudio, audio.length, 2 + markerBytes.length)
                .put((byte) 0xec).put((byte) (0x80 | markerBytes.length)).put(markerBytes);
        try (var decoder = new VoiceDecoderCleanupFixture(scratch, outcome, failDeletion)) {
            doAnswer(invocation -> {
                decoder.validate(invocation.getArgument(0));
                return null;
            }).when(validator).validate(any(byte[].class));

            var response = post(fixture, key, markedAudio);
            error(response, status, code);
            assertThat(response.body()).doesNotContain(marker, scratch.toString(), "test.webm", "TEMP_STORAGE_FAILED");
            assertThat(output.getAll()).doesNotContain(marker, scratch.toString(), "test.webm");
            if (failDeletion) {
                assertThat(decoder.leftover()).isDirectory();
                assertThat(output.getAll()).contains("발화 음성 검증 환경 장애 (TEMP_STORAGE_FAILED)");
            } else {
                assertThat(scratch).isEmptyDirectory();
                assertThat(output.getAll()).doesNotContain("발화 음성 검증 환경 장애");
            }
            assertThat(count(fixture)).isZero();
            verifyNoInteractions(context, gateway);
            verify(uploads, timeout(5000)).release();
            assertUploadFilesCleaned();

            decoder.recover();
            accepted(post(fixture, key, markedAudio), fixture, key);
            verify(gateway).request(any());
            verify(uploads, timeout(5000).times(2)).release();
            assertUploadFilesCleaned();
            assertThat(scratch).isEmptyDirectory();
        }
    }

    @ParameterizedTest
    @CsvSource({
            "PROBE, 137, NONE", "PROBE, 137, RECORD", "PROBE, 137, TRUNCATED",
            "DECODE, 137, NONE", "DECODE, 137, RECORD", "DECODE, 137, TRUNCATED",
            "PROBE, 183, NONE", "PROBE, 187, TRUNCATED", "DECODE, 183, TRUNCATED", "DECODE, 187, NONE"
    })
    void distinguishesToolExitFromInvalidInputAndReturnsUploadResources(Stage stage, int exitCode, Output toolOutput,
            @TempDir Path scratch) throws Exception {
        assumeTrue(exitCode != 137 || OS.LINUX.isCurrentOs(), "137의 실행 장애 분류는 Linux에 적용한다.");
        var fixture = fixture(true);
        var key = UUID.randomUUID();
        var tool = new VoiceToolExitFixture(scratch, stage, exitCode, toolOutput);
        doAnswer(invocation -> {
            tool.validate(invocation.getArgument(0));
            return null;
        }).when(validator).validate(any(byte[].class));

        var response = post(fixture, key, audio);
        if (exitCode == 137) {
            error(response, 500, "INTERNAL_ERROR");
        } else {
            error(response, 415, "AUDIO_FORMAT_UNSUPPORTED");
        }
        assertThat(count(fixture)).isZero();
        verifyNoInteractions(context, gateway);
        verify(uploads, timeout(5000)).release();
        assertThat(scratch).isEmptyDirectory();
        assertUploadFilesCleaned();

        tool.recover();
        accepted(post(fixture, key, audio), fixture, key);
        verify(gateway).request(any());
        verify(uploads, timeout(5000).times(2)).release();
        assertThat(scratch).isEmptyDirectory();
        assertUploadFilesCleaned();
    }

    private Fixture fixture(boolean linked) {
        var account = UUID.randomUUID();
        var securityContext = UUID.randomUUID();
        var child = UUID.randomUUID();
        var conversation = UUID.randomUUID();
        jdbc.update("INSERT INTO accounts (id, email) VALUES (?, ?)", account, account + "@example.invalid");
        jdbc.update("INSERT INTO session_security (id, account_id, session_version) VALUES (?, ?, 0)", securityContext, account);
        jdbc.update("""
                INSERT INTO children (id, account_id, name, nickname, birth_date, gender, character_id)
                VALUES (?, ?, '가나다', '별이', DATE '2020-05-12', 'FEMALE', 'test-character')
                """, child, account);
        jdbc.update("""
                INSERT INTO conversations (id, child_id, client_request_id, service_date, scheduled_end_at,
                    status, summary_status, started_at)
                VALUES (?, ?, ?, DATE '2026-10-03', '2026-10-04T00:00:00+09:00', 'ACTIVE', 'NOT_STARTED', ?)
                """, conversation, child, UUID.randomUUID(), NOW.minusHours(1));
        if (linked) {
            jdbc.update("INSERT INTO conversation_session_links (session_security_id, conversation_id, bound_at) VALUES (?, ?, ?)",
                    securityContext, conversation, NOW.minusMinutes(5));
        }
        return sessionFixture(account, securityContext, child, conversation);
    }

    private Fixture linkedSession(Fixture fixture) {
        var securityContext = UUID.randomUUID();
        jdbc.update("INSERT INTO session_security (id, account_id, session_version) VALUES (?, ?, 0)", securityContext, fixture.accountId());
        jdbc.update("INSERT INTO conversation_session_links (session_security_id, conversation_id, bound_at) VALUES (?, ?, ?)",
                securityContext, fixture.conversationId(), NOW.minusMinutes(5));
        return sessionFixture(fixture.accountId(), securityContext, fixture.childId(), fixture.conversationId());
    }

    private Fixture sessionFixture(UUID account, UUID securityContext, UUID child, UUID conversation) {
        Session session = sessions.createSession();
        var security = SecurityContextHolder.createEmptyContext();
        security.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(account.toString(), null,
                List.of(new SimpleGrantedAuthority("ROLE_USER"))));
        session.setAttribute("accountId", account);
        session.setAttribute("securityContextId", securityContext);
        session.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY, security);
        var response = new MockHttpServletResponse();
        cookies.writeCookieValue(new CookieSerializer.CookieValue(new MockHttpServletRequest(), response, session.getId()));
        var cookie = MockCookie.parse(response.getHeader("Set-Cookie"));
        return new Fixture(account, child, conversation, session.getId(), cookie.getName() + "=" + cookie.getValue());
    }

    private String csrf(Fixture fixture) throws Exception {
        var result = HTTP.send(HttpRequest.newBuilder(uri("/api/v1/auth/csrf")).header("Cookie", fixture.cookie()).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(result.statusCode()).isEqualTo(200);
        return JSON.readTree(result.body()).path("token").stringValue();
    }

    private HttpResponse<String> post(Fixture fixture, UUID key, byte[] bytes) throws Exception {
        return send(fixture, multipart(key, bytes, "audio/webm;codecs=opus", ""), csrf(fixture), true);
    }

    private HttpResponse<String> send(Fixture fixture, byte[] body, String csrf, boolean includeCsrfHeader) throws Exception {
        return send(fixture, body, csrf, includeCsrfHeader, VOICE_CONTENT_TYPE);
    }

    private HttpResponse<String> send(Fixture fixture, byte[] body, String csrf, boolean includeCsrfHeader,
                                      String contentType) throws Exception {
        var call = HttpRequest.newBuilder(uri(fixture.path())).timeout(Duration.ofSeconds(25))
                .header("Cookie", fixture.cookie() + "; XSRF-TOKEN=" + csrf);
        if (contentType != null) {
            call.header(HttpHeaders.CONTENT_TYPE, contentType);
        }
        if (includeCsrfHeader) {
            call.header("X-XSRF-TOKEN", csrf);
        }
        return HTTP.send(call.POST(HttpRequest.BodyPublishers.ofByteArray(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest.Builder multipartRequest(String path, String method, byte[] body, boolean chunked) {
        // 길이를 모르는 publisher는 HTTP/1.1에서 chunked 전송으로 이어진다.
        var publisher = chunked ? HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(body))
                : HttpRequest.BodyPublishers.ofByteArray(body);
        assertThat(publisher.contentLength()).isEqualTo(chunked ? -1L : body.length);
        return HttpRequest.newBuilder(uri(path)).timeout(Duration.ofSeconds(25))
                .header(HttpHeaders.CONTENT_TYPE, VOICE_CONTENT_TYPE).method(method, publisher);
    }

    private HttpRequest.Builder duplicateContentTypeRequest(Fixture fixture, byte[] body, String first, String second) {
        var request = multipartRequest(fixture.path(), "POST", body, false)
                .setHeader(HttpHeaders.CONTENT_TYPE, first).header(HttpHeaders.CONTENT_TYPE, second);
        assertThat(request.build().headers().allValues(HttpHeaders.CONTENT_TYPE)).containsExactly(first, second);
        return request;
    }

    private void assertVoiceHeaderRejected(HttpResponse<String> response, Fixture fixture, RequestAccesses accesses) {
        error(response, 415, "AUDIO_FORMAT_UNSUPPORTED");
        var fields = JSON.readTree(response.body()).path("error").path("fields");
        assertThat(fields.isArray()).isTrue();
        assertThat(fields.size()).isZero();
        assertVoiceUploadUnread(fixture, accesses);
    }

    private void assertVoiceUploadUnread(Fixture fixture, RequestAccesses accesses) {
        assertThat(accesses.body().get()).isZero();
        assertThat(accesses.partsAndParameters().get()).isZero();
        verifyNoInteractions(uploads, validator, turns, context, gateway);
        assertThat(count(fixture)).isZero();
        assertUploadFilesCleaned();
    }

    private void assertVoiceUploadAcceptedAndReplayed(Fixture fixture, UUID key, String token, byte[] body,
                                                       int expectedReleases) throws Exception {
        var first = accepted(send(fixture, body, token, true), fixture, key);
        var firstDeadline = deadline(fixture);
        doReturn(NOW.plusSeconds(4)).when(conversations).currentTime();
        assertThat(accepted(send(fixture, body, token, true), fixture, key)).isEqualTo(first);
        assertThat(deadline(fixture)).isEqualTo(firstDeadline);
        assertThat(count(fixture)).isOne();
        verify(validator).validate(audio);
        verify(context).read(any());
        verify(gateway).request(any());
        verify(uploads, timeout(5000).times(expectedReleases)).release();
        assertUploadFilesCleaned();
    }

    private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> sendVoiceUpload(Fixture fixture, byte[] body, String csrf, boolean chunked) throws Exception {
        return send(voiceUploadRequest(fixture, body, csrf, chunked));
    }

    private HttpRequest.Builder voiceUploadRequest(Fixture fixture, byte[] body, String csrf, boolean chunked) {
        return multipartRequest(fixture.path(), "POST", body, chunked)
                .header("Cookie", fixture.cookie() + "; XSRF-TOKEN=" + csrf).header("X-XSRF-TOKEN", csrf);
    }

    private void assertSaturated(Fixture fixture, UUID key, String csrf, AtomicInteger parts) throws Exception {
        var response = send(fixture, multipart(key, audio, "audio/webm", ""), csrf, true);
        assertThat(response.statusCode()).isEqualTo(500);
        assertSaturationError(JSON.readTree(response.body()), response.headers().firstValue("X-Request-ID").orElseThrow());
        assertThat(parts.get()).isZero();
        assertThat(count(fixture)).isZero();
    }

    private void assertSaturationError(JsonNode body, String requestId) {
        assertThat(body.propertyNames()).containsExactly("error");
        var detail = body.path("error");
        assertThat(detail.propertyNames()).containsExactlyInAnyOrder("code", "message", "requestId", "fields");
        assertThat(detail.path("code").stringValue()).isEqualTo("INTERNAL_ERROR");
        assertThat(detail.path("message").stringValue()).isEqualTo("요청을 처리할 수 없습니다. 잠시 후 다시 시도해 주세요.");
        assertThat(detail.path("requestId").stringValue()).isNotBlank().isEqualTo(requestId);
        assertThat(detail.path("fields").isArray()).isTrue();
        assertThat(detail.path("fields").size()).isZero();
    }

    private void assertDatabaseWaiters(Collection<Integer> waiters, int blocker) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (waiters.stream().allMatch(pid -> Boolean.TRUE.equals(jdbc.queryForObject(
                    "SELECT ? = ANY(pg_blocking_pids(?))", Boolean.class, blocker, pid)))) {
                return;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("예상한 PostgreSQL 잠금 대기가 확인되지 않았습니다.");
    }

    private static void awaitStage(CountDownLatch stage) {
        try {
            assertThat(stage.await(12, TimeUnit.SECONDS)).isTrue();
        }
        catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new AssertionError("발화 검증 대기가 중단되었습니다.", failure);
        }
    }

    private CompletableFuture<Long> uploadFilesAtSlotRelease() {
        var filesAtRelease = new CompletableFuture<Long>();
        doAnswer(invocation -> {
            long fileCount;
            // 요청 회수 전에 실제 슬롯을 반환하는 순간의 폴더를 기록한다.
            try (var multipart = Files.list(uploadRoot.resolve("multipart"));
                 var decoder = Files.list(uploadRoot.resolve("decoder"))) {
                fileCount = multipart.count() + decoder.count();
            }
            finally {
                invocation.callRealMethod();
            }
            filesAtRelease.complete(fileCount);
            return null;
        }).when(uploads).release();
        return filesAtRelease;
    }

    private void assertUploadFilesCleaned() {
        assertThat(uploadRoot.resolve("multipart")).isEmptyDirectory();
        assertThat(uploadRoot.resolve("decoder")).isEmptyDirectory();
    }

    private URI uri(String path) {
        return URI.create("http://localhost:" + port + path);
    }

    private static byte[] paddedAudio(int size) {
        var padded = Arrays.copyOf(audio, size);
        // 길이 미지정 Segment에 EBML Void를 덧붙여 실제 WebM의 길이만 늘린다.
        ByteBuffer.wrap(padded, audio.length, 5).put((byte) 0xec).putInt(0x10000000 | (size - audio.length - 5));
        return padded;
    }

    private byte[] multipart(UUID key, byte[] bytes, String mediaType, String extra) {
        return multipart(key.toString(), bytes, mediaType, extra);
    }

    private byte[] multipart(String key, byte[] bytes, String mediaType, String extra) {
        return multipart(key, bytes, mediaType, extra, "");
    }

    private byte[] multipart(String key, byte[] bytes, String mediaType, String extra, String audioDispositionSuffix) {
        return multipart(key, bytes, mediaType, extra, KEY_DISPOSITION, AUDIO_DISPOSITION + audioDispositionSuffix, "");
    }

    private byte[] multipartWithKeyContentTypes(UUID key, String... contentTypes) {
        var headers = new StringBuilder();
        for (var type : contentTypes) {
            headers.append("Content-Type: ").append(type).append("\r\n");
        }
        return multipart(key.toString(), audio, "audio/webm", "", KEY_DISPOSITION, AUDIO_DISPOSITION, headers.toString());
    }

    private byte[] multipartWithDispositions(UUID key, String keyDisposition, String audioDisposition) {
        return multipart(key.toString(), audio, "audio/webm", "",
                keyDisposition == null ? KEY_DISPOSITION : keyDisposition,
                audioDisposition == null ? AUDIO_DISPOSITION : audioDisposition, "");
    }

    private byte[] multipart(String key, byte[] bytes, String mediaType, String extra, String keyDisposition,
                             String audioDisposition, String keyHeaders) {
        return multipart(key, bytes, mediaType, extra, keyDisposition, audioDisposition, keyHeaders, BOUNDARY);
    }

    private byte[] multipart(String key, byte[] bytes, String mediaType, String extra, String keyDisposition,
                             String audioDisposition, String keyHeaders, String boundary) {
        var output = new ByteArrayOutputStream();
        var audioHeaders = mediaType == null ? "" : "Content-Type: " + mediaType + "\r\n";
        output.writeBytes(("--" + boundary + "\r\nContent-Disposition: " + keyDisposition + "\r\n" + keyHeaders + "\r\n"
                + key + "\r\n--" + boundary + "\r\nContent-Disposition: " + audioDisposition + "\r\n"
                + audioHeaders + "\r\n").getBytes(StandardCharsets.UTF_8));
        output.writeBytes(bytes);
        output.writeBytes(("\r\n" + extra + "--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        return output.toByteArray();
    }

    private JsonNode accepted(HttpResponse<String> response, Fixture fixture, UUID key) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(202);
        var data = JSON.readTree(response.body()).path("data");
        assertThat(data.propertyNames()).containsExactlyInAnyOrder("turnId", "clientRequestId", "status", "statusUrl");
        assertThat(data.path("turnId").stringValue()).isEqualTo(turnId(fixture).toString());
        assertThat(data.path("clientRequestId").stringValue()).isEqualTo(key.toString());
        assertThat(data.path("status").stringValue()).isEqualTo("PROCESSING");
        assertThat(data.path("statusUrl").stringValue()).isEqualTo(fixture.path() + "/" + turnId(fixture));
        return data;
    }

    private void error(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(JSON.readTree(response.body()).path("error").path("code").stringValue()).isEqualTo(code);
    }

    private void assertBodyValidationError(HttpResponse<String> response) {
        error(response, 400, "VALIDATION_FAILED");
        var fields = JSON.readTree(response.body()).path("error").path("fields");
        assertThat(fields.size()).isEqualTo(1);
        assertThat(fields.path(0).path("field").stringValue()).isEqualTo("body");
    }

    private UUID turnId(Fixture fixture) {
        return jdbc.queryForObject("SELECT id FROM conversation_turns WHERE conversation_id = ?", UUID.class, fixture.conversationId());
    }

    private String state(Fixture fixture) {
        return jdbc.queryForObject("SELECT status FROM conversation_turns WHERE conversation_id = ?", String.class, fixture.conversationId());
    }

    private String turnError(Fixture fixture) {
        return jdbc.queryForObject("SELECT error_code FROM conversation_turns WHERE conversation_id = ?", String.class, fixture.conversationId());
    }

    private void assertMidnightEnd(Fixture fixture, OffsetDateTime endedAt, int sessions) {
        assertThat(jdbc.queryForObject("""
                SELECT status = 'ENDED' AND end_reason = 'MIDNIGHT' AND end_requested_at = scheduled_end_at
                    AND ended_at = ? AND summary_status = 'EMPTY' FROM conversations WHERE id = ?
                """, Boolean.class, endedAt, fixture.conversationId())).isTrue();
        assertThat(jdbc.queryForList("""
                SELECT end_recovery_until FROM conversation_session_links WHERE conversation_id = ?
                """, OffsetDateTime.class, fixture.conversationId())).hasSize(sessions)
                .allSatisfy(deadline -> assertThat(deadline).isEqualTo(endedAt.plusSeconds(600)));
    }

    private OffsetDateTime deadline(Fixture fixture) {
        return jdbc.queryForObject("SELECT processing_deadline_at FROM conversation_turns WHERE conversation_id = ?",
                OffsetDateTime.class, fixture.conversationId());
    }

    private int count(Fixture fixture) {
        return jdbc.queryForObject("SELECT count(*) FROM conversation_turns WHERE conversation_id = ?", Integer.class,
                fixture.conversationId());
    }

    private record Fixture(UUID accountId, UUID childId, UUID conversationId, String sessionId, String cookie) {
        private String path() {
            return "/api/v1/children/%s/conversations/%s/turns".formatted(childId, conversationId);
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class MultipartObservations {

        @Bean
        MultipartRequestProbe multipartRequestProbe() {
            return new MultipartRequestProbe();
        }

        @Bean
        FilterRegistrationBean<Filter> multipartRequestObserver(MultipartRequestProbe probe) {
            Filter observer = (request, response, chain) -> {
                var http = (HttpServletRequest) request;
                var accesses = probe.watched.get(http.getRequestURI());
                if (accesses == null) {
                    chain.doFilter(request, response);
                    return;
                }
                chain.doFilter(new HttpServletRequestWrapper(http) {
                    @Override
                    public ServletInputStream getInputStream() throws IOException {
                        accesses.body().incrementAndGet();
                        return super.getInputStream();
                    }

                    @Override
                    public BufferedReader getReader() throws IOException {
                        accesses.body().incrementAndGet();
                        return super.getReader();
                    }

                    @Override
                    public Collection<Part> getParts() throws IOException, ServletException {
                        accesses.partsAndParameters().incrementAndGet();
                        return super.getParts();
                    }

                    @Override
                    public Part getPart(String name) throws IOException, ServletException {
                        accesses.partsAndParameters().incrementAndGet();
                        return super.getPart(name);
                    }

                    @Override
                    public String getParameter(String name) {
                        accesses.partsAndParameters().incrementAndGet();
                        return super.getParameter(name);
                    }

                    @Override
                    public Map<String, String[]> getParameterMap() {
                        accesses.partsAndParameters().incrementAndGet();
                        return super.getParameterMap();
                    }

                    @Override
                    public Enumeration<String> getParameterNames() {
                        accesses.partsAndParameters().incrementAndGet();
                        return super.getParameterNames();
                    }

                    @Override
                    public String[] getParameterValues(String name) {
                        accesses.partsAndParameters().incrementAndGet();
                        return super.getParameterValues(name);
                    }
                }, response);
            };
            var registration = new FilterRegistrationBean<>(observer);
            registration.setOrder(Ordered.HIGHEST_PRECEDENCE);
            return registration;
        }
    }

    private static class MultipartRequestProbe {
        private final Map<String, RequestAccesses> watched = new ConcurrentHashMap<>();

        private AtomicInteger watch(String path) {
            return watchRequest(path).partsAndParameters();
        }

        private RequestAccesses watchRequest(String path) {
            return watched.computeIfAbsent(path, _ -> new RequestAccesses(new AtomicInteger(), new AtomicInteger()));
        }

        private void clear() {
            watched.clear();
        }
    }

    private record RequestAccesses(AtomicInteger partsAndParameters, AtomicInteger body) { }
}
