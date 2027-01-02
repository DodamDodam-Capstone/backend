package com.dodamdodam.backend.home.api;

import com.dodamdodam.backend.TestcontainersConfiguration;
import com.dodamdodam.backend.auth.session.AuthenticatedSession;
import com.dodamdodam.backend.auth.session.AuthenticatedSessionService;
import com.zaxxer.hikari.HikariDataSource;
import com.dodamdodam.backend.auth.session.SessionSecurityRepository;
import com.dodamdodam.backend.conversation.api.CookieRenewalGate;
import com.dodamdodam.backend.conversation.application.AllowedTextPolicy;
import com.dodamdodam.backend.conversation.application.ConversationClosureCoordinator;
import com.dodamdodam.backend.conversation.application.ConversationClosureCoordinator.Trigger;
import com.dodamdodam.backend.conversation.application.TurnAcceptanceService;
import com.dodamdodam.backend.conversation.application.TurnAcceptanceService.Acceptance;
import com.dodamdodam.backend.conversation.application.TurnResultService;
import com.dodamdodam.backend.conversation.domain.TextVisibility;
import com.dodamdodam.backend.conversation.infrastructure.ConversationRepository;
import com.dodamdodam.backend.conversation.infrastructure.ConversationClosureRepository;
import com.dodamdodam.backend.home.dto.ChildHome;
import com.dodamdodam.backend.home.application.ChildHomeService;
import com.jayway.jsonpath.JsonPath;
import jakarta.servlet.http.Cookie;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CompletableFuture;
import java.util.ArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicBoolean;
import java.time.temporal.ChronoUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.concurrent.atomic.AtomicInteger;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.core.MethodParameter;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockCookie;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.session.Session;
import org.springframework.session.SessionRepository;
import org.springframework.session.jdbc.JdbcIndexedSessionRepository;
import org.springframework.session.web.http.CookieSerializer;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.times;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.any;

/** PostgreSQL·업무 인증·Spring Session·실제 HTTP는 그대로 실행하고 대화 판정 시각만 고정한다. */
@Import({TestcontainersConfiguration.class, ChildHomeContractTests.ResponseGate.class})
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.session.jdbc.cleanup-cron=-", "app.security.allowed-origins=http://localhost:5173",
        "logging.level.org.springframework.security=INFO", "logging.level.org.springframework.session=INFO"})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Timeout(40)
class ChildHomeContractTests {

    private static final OffsetDateTime NOW = OffsetDateTime.parse("2026-10-03T13:00:00+09:00");
    private static final OffsetDateTime MIDNIGHT = OffsetDateTime.parse("2026-10-04T00:00:00+09:00");
    private static final OffsetDateTime JOINED = OffsetDateTime.parse("2026-10-01T06:00:00+09:00");
    @Autowired private JdbcTemplate jdbc;
    @MockitoSpyBean private JdbcIndexedSessionRepository sessions;
    @Autowired @Qualifier("cookieSerializer") private CookieSerializer cookies;
    @Autowired private SessionSecurityRepository security;
    @MockitoSpyBean private ConversationClosureCoordinator closure;
    @Autowired private TurnAcceptanceService acceptance;
    @Autowired private TurnResultService results;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private ResponseGate responseGate;
    @Autowired private HikariDataSource dataSource;
    @LocalServerPort private int port;
    @MockitoSpyBean private ConversationRepository conversations;
    @MockitoSpyBean private ConversationClosureRepository expiration;
    @MockitoSpyBean private AuthenticatedSessionService authentication;
    @MockitoSpyBean private ChildHomeService homes;
    private HttpClient client;
    private final AtomicReference<Supplier<OffsetDateTime>> homeClock = new AtomicReference<>(() -> NOW);

    @BeforeEach
    void prepare() {
        responseGate.reset();
        client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        jdbc.update("DELETE FROM conversation_session_links");
        jdbc.update("DELETE FROM conversation_turns");
        jdbc.update("DELETE FROM conversations");
        jdbc.update("DELETE FROM SPRING_SESSION");
        jdbc.update("DELETE FROM email_verifications");
        jdbc.update("DELETE FROM children");
        jdbc.update("DELETE FROM guardian_pins");
        jdbc.update("DELETE FROM session_security");
        jdbc.update("DELETE FROM accounts");
        jdbc.update("DELETE FROM auth_rate_limits");
        // 프록시의 MANDATORY를 호출하지 않고 stub을 설치하며 실제 요청에서는 인증 SQL을 모두 실행한다.
        AuthenticatedSessionService target = AopTestUtils.getUltimateTargetObject(authentication);
        doAnswer(invocation -> {
            invocation.callRealMethod();
            return homeClock.get().get();
        }).when(target).requireCurrentStoredSessionCheckedAt(any(), any());
        now(NOW);
    }

    @AfterEach
    void finish() {
        responseGate.reset();
        client.close();
    }

    /** 문서가 있는 아이도 기존 Home 공개 계약과 로그에 원문을 추가하지 않는다. */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void returnsTheExactHomeContractWithoutCreatingConversationTurnOrLinkRows(CapturedOutput output) throws Exception {
        var browser = authenticated();
        var child = child(browser.accountId(), JOINED);
        var document = "[synthetic-home-personalization] 별 관찰 놀이를 좋아한다.";
        jdbc.update("UPDATE children SET personalization_document = ? WHERE id = ?", document, child);
        var before = businessRows();
        assertThat(sessions.findById(browser.sessionId())).isNotNull();

        var response = home(browser, child);

        assertOk(response);
        assertThat(object(response, "$")).containsOnlyKeys("data");
        assertThat(object(response, "$.data")).containsOnlyKeys("child", "greeting", "joinedAt", "daysTogether",
                "activeConversationId", "menus", "availability")
                .containsEntry("greeting", "별이, 오늘도 반가워!")
                .containsEntry("joinedAt", "2026-10-01T06:00:00+09:00")
                .containsEntry("daysTogether", 3).containsEntry("activeConversationId", null);
        assertThat(object(response, "$.data.child")).containsOnlyKeys("childId", "name", "nickname", "characterId")
                .containsEntry("childId", child.toString()).containsEntry("name", "가나")
                .containsEntry("nickname", "별이").containsEntry("characterId", "test-character");
        assertThat(object(response, "$.data.availability")).containsOnlyKeys("timeZone", "serverTime", "serviceDate",
                "opensAt", "closesAt", "canEnter", "reason", "nextOpensAt")
                .containsEntry("timeZone", "Asia/Seoul").containsEntry("serverTime", "2026-10-03T13:00:00+09:00")
                .containsEntry("serviceDate", "2026-10-03").containsEntry("opensAt", "2026-10-03T08:00:00+09:00")
                .containsEntry("closesAt", "2026-10-04T00:00:00+09:00").containsEntry("canEnter", true)
                .containsEntry("reason", null).containsEntry("nextOpensAt", null);
        assertMenus(response, true);
        assertThat(response.body()).doesNotContain(browser.contextId().toString(), "2020-05-12");
        assertThat(response.body()).doesNotContain(document, "personalizationDocument", "personalization_document");
        assertError(home(authenticated(), child), 404, "RESOURCE_NOT_FOUND");
        assertThat(output.getAll()).doesNotContain(document);
        assertThat(businessRows()).isEqualTo(before);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"application/json", "*/*", "application/*",
            "application/vnd.example+json, application/json", "application/json, text/plain, */*",
            "application/xml;q=1.0, application/json;q=0.5", "application/json;q=0"})
    void acceptedMediaTypesReturnJsonThroughBothHomeLookups(String accept) throws Exception {
        var browser = authenticated();
        var child = child(browser.accountId(), JOINED);
        var before = businessRows();
        var request = request("/api/v1/children/" + child + "/home", browser).GET();
        if (accept != null) {
            request.header("Accept", accept);
        }
        // q=0은 현재 Spring MVC의 알려진 200 동작이며 별도 협상 정책으로 강화하지 않는다.
        var response = send(request.build());

        assertOk(response);
        var contentType = MediaType.parseMediaType(response.headers().firstValue("Content-Type").orElseThrow());
        assertThat(contentType.getType()).isEqualTo("application");
        assertThat(contentType.getSubtype()).isEqualTo("json");
        assertThat(object(response, "$")).containsOnlyKeys("data");
        assertThat(object(response, "$.data.child")).containsEntry("childId", child.toString());
        verify(homes, times(2)).getHome(any(), eq(child), eq(browser.sessionId()));
        assertThat(businessRows()).isEqualTo(before);
    }

    @ParameterizedTest
    @CsvSource({"application/xml,DEADLINE", "text/html,DEADLINE", "application/vnd.example+json,DEADLINE",
            "application/xml,MIDNIGHT", "text/html,MIDNIGHT", "application/vnd.example+json,MIDNIGHT"})
    void rejectsUnsupportedAcceptBeforeExpirationOrClosure(String accept, String boundary) throws Exception {
        var fixture = prepareHomeRecheck(boundary);
        now(fixture.recheckAt());
        var before = businessRows();

        var response = send(request("/api/v1/children/" + fixture.child() + "/home", fixture.browser())
                .header("Accept", accept).GET().build());

        assertThat(response.statusCode()).as(response.body()).isEqualTo(406);
        assertThat(response.body()).doesNotContain("\"data\"", "별이", "가나", "Exception", "org.springframework",
                "com.dodamdodam", fixture.browser().sessionId(), fixture.browser().contextId().toString());
        assertHeaders(response);
        verifyNoInteractions(homes);
        // 세션 갱신·요청 예산과 분리해 발화·대화·연결의 모든 업무 열을 비교한다.
        assertThat(businessRows()).isEqualTo(before);
    }

    @ParameterizedTest
    @CsvSource({"application/xml,ANONYMOUS", "text/html,ANONYMOUS", "application/vnd.example+json,ANONYMOUS",
            "application/xml,DELETED", "text/html,DELETED", "application/vnd.example+json,DELETED",
            "application/xml,EXPIRED", "text/html,EXPIRED", "application/vnd.example+json,EXPIRED"})
    void invalidAuthenticationPrecedesUnsupportedAcceptThroughRealHttp(String accept, String invalidation) throws Exception {
        var fixture = prepareHomeRecheck("MIDNIGHT");
        var browser = fixture.browser();
        now(fixture.recheckAt());
        var before = businessRows();
        if (invalidation.equals("DELETED")) {
            sessions.deleteById(browser.sessionId());
        } else if (invalidation.equals("EXPIRED")) {
            jdbc.update("""
                    UPDATE session_security SET created_at = clock_timestamp() - INTERVAL '2 hours',
                        expires_at = clock_timestamp() - INTERVAL '1 hour' WHERE id = ?
                    """, browser.contextId());
        }

        var response = send(request("/api/v1/children/" + fixture.child() + "/home",
                invalidation.equals("ANONYMOUS") ? null : browser).header("Accept", accept).GET().build());

        assertError(response, 401, "AUTHENTICATION_REQUIRED");
        verifyNoInteractions(homes);
        assertNoRenewalCookie(response);
        assertThat(businessRows()).isEqualTo(before);
    }

    @ParameterizedTest
    @CsvSource({
            "2026-10-03T07:59:59+09:00,false,2026-10-03,2026-10-04,3",
            "2026-10-03T07:59:59.999999+09:00,false,2026-10-03,2026-10-04,3",
            "2026-10-03T08:00:00+09:00,true,2026-10-03,2026-10-04,3",
            "2026-10-03T23:59:59+09:00,true,2026-10-03,2026-10-04,3",
            "2026-10-03T23:59:59.999999+09:00,true,2026-10-03,2026-10-04,3",
            "2026-10-04T00:00:00+09:00,false,2026-10-04,2026-10-05,4"
    })
    void usesKstOpeningAndMidnightBoundariesThroughRealHttp(String time, boolean open, String date, String nextDate,
            int days) throws Exception {
        var browser = authenticated();
        var child = child(browser.accountId(), JOINED);
        now(OffsetDateTime.parse(time));

        var response = home(browser, child);

        assertOk(response);
        assertAvailability(response, open, open ? null : "OUTSIDE_SERVICE_HOURS");
        assertThat(object(response, "$.data.availability")).containsEntry("serviceDate", date)
                .containsEntry("opensAt", date + "T08:00:00+09:00")
                .containsEntry("closesAt", nextDate + "T00:00:00+09:00")
                .containsEntry("nextOpensAt", open ? null : date + "T08:00:00+09:00");
        assertThat(object(response, "$.data")).containsEntry("daysTogether", days).containsEntry("activeConversationId", null);
        assertMenus(response, open);
        assertCounts(0, 0, 0);
    }

    @ParameterizedTest
    @CsvSource({
            "2026-10-02T15:00:00Z,2026-10-03T08:00:00+09:00,1",
            "2026-10-03T23:59:59+09:00,2026-10-04T00:00:00+09:00,2",
            "2026-10-31T14:59:59Z,2026-10-31T15:00:00Z,2",
            "2026-12-31T23:59:59+09:00,2027-01-01T00:00:00+09:00,2",
            "2024-02-28T23:59:59+09:00,2024-03-01T00:00:00+09:00,3"
    })
    void countsThePersistedRegistrationDayInclusivelyAcrossCalendarChanges(String joined, String time, int days)
            throws Exception {
        var browser = authenticated();
        var registeredAt = OffsetDateTime.parse(joined);
        var child = child(browser.accountId(), registeredAt);
        now(OffsetDateTime.parse(time));

        var response = home(browser, child);

        assertOk(response);
        assertThat(object(response, "$.data")).containsEntry("daysTogether", days);
        String exposed = JsonPath.read(response.body(), "$.data.joinedAt");
        assertThat(OffsetDateTime.parse(exposed).toInstant()).isEqualTo(registeredAt.toInstant());
        assertThat(exposed).endsWith("+09:00");
        assertCounts(0, 0, 0);
    }

    @Test
    void anonymousAndMalformedRequestsKeepTheAuthenticationAndValidationOrder() throws Exception {
        var browser = authenticated();
        assertError(send(request("/api/v1/children/not-a-uuid/home", null).GET().build()), 401, "AUTHENTICATION_REQUIRED");
        assertError(send(request("/api/v1/children/not-a-uuid/home", browser).GET().build()), 400, "VALIDATION_FAILED");
        assertCounts(0, 0, 0);
    }

    @ParameterizedTest
    @ValueSource(strings = {"REVOKED", "EXPIRED", "VERSION", "FRAMEWORK_SESSION_DELETED", "FRAMEWORK_SESSION_EXPIRED"})
    void rejectsInvalidRealSessionsWithoutCleaningBusinessRows(String invalidation) throws Exception {
        var browser = authenticated();
        var child = child(browser.accountId(), JOINED);
        start(browser, child);
        var before = businessRows();
        switch (invalidation) {
            case "REVOKED" -> security.revokeCurrentContext(browser.accountId(), browser.contextId());
            case "EXPIRED" -> jdbc.update("""
                    UPDATE session_security SET created_at = clock_timestamp() - INTERVAL '2 hours',
                        expires_at = clock_timestamp() - INTERVAL '1 hour' WHERE id = ?
                    """, browser.contextId());
            case "VERSION" -> jdbc.update("UPDATE accounts SET session_version = session_version + 1 WHERE id = ?", browser.accountId());
            case "FRAMEWORK_SESSION_EXPIRED" -> expireFrameworkSession(browser);
            default -> sessions.deleteById(browser.sessionId());
        }

        assertError(home(browser, child), 401, "AUTHENTICATION_REQUIRED");
        assertThat(businessRows()).isEqualTo(before);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void missingAndForeignChildrenAre404AndForeignOverdueConversationIsNeverCleaned(boolean missing) throws Exception {
        var owner = authenticated();
        var foreignChild = child(owner.accountId(), JOINED);
        now(NOW.minusDays(1));
        var conversation = start(owner, foreignChild);
        var attacker = authenticated();
        now(NOW);
        var before = businessRows();

        var response = home(attacker, missing ? UUID.randomUUID() : foreignChild);

        assertError(response, 404, "RESOURCE_NOT_FOUND");
        assertThat(response.body()).doesNotContain(foreignChild.toString(), conversation.toString(), "가나", "별이");
        assertThat(businessRows()).isEqualTo(before);
        assertThat(conversation(conversation)).containsEntry("status", "ACTIVE");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void activeIdRequiresTheCurrentContextLinkAndRepeatedEntryNeverRebinds(boolean linked) throws Exception {
        var original = authenticated();
        var child = child(original.accountId(), JOINED);
        var conversation = start(original, child);
        var browser = linked ? original : authenticated(original.accountId());
        var before = businessRows();

        for (int visit = 0; visit < 2; visit++) {
            var response = home(browser, child);
            assertOk(response);
            assertAvailability(response, true, null);
            assertThat(object(response, "$.data")).containsEntry("activeConversationId", linked ? conversation.toString() : null);
        }
        assertThat(businessRows()).isEqualTo(before);
        assertCounts(1, 0, 1);
    }

    @Test
    void closingRetainsTheFirstBoundaryDeadlineAndBindingWhileWorkIsStillPending() throws Exception {
        var browser = authenticated();
        var child = child(browser.accountId(), JOINED);
        var conversation = start(browser, child);
        var turn = accept(browser, child, conversation, NOW.plusSeconds(1));
        end(browser, child, conversation, NOW.plusSeconds(10));
        var before = businessRows();
        now(NOW.plusSeconds(20));

        var response = home(browser, child);

        assertOk(response);
        assertAvailability(response, false, "CONVERSATION_CLOSING");
        assertThat(object(response, "$.data")).containsEntry("activeConversationId", null);
        assertThat(object(response, "$.data.availability")).containsEntry("nextOpensAt", null);
        assertMenus(response, false);
        assertThat(businessRows()).isEqualTo(before);
        assertThat(turn(turn.turn().turnId())).containsEntry("status", "PROCESSING");
        assertThat(time("SELECT processing_deadline_at FROM conversation_turns WHERE id = ?", turn.turn().turnId()))
                .isEqualTo(turn.processingDeadlineAt().toInstant());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void endedAllowsANewConversationOnTheSameDayWithoutWaitingForOrExecutingSummary(boolean allowedText) throws Exception {
        var browser = authenticated();
        var child = child(browser.accountId(), JOINED);
        var previous = start(browser, child);
        if (allowedText) {
            terminal(browser, child, previous, NOW.plusSeconds(1), true);
        }
        end(browser, child, previous, NOW.plusSeconds(10));
        var before = businessRows();
        var oldRow = conversation(previous);
        var oldLink = link(browser, previous);
        assertThat(oldRow).containsEntry("status", "ENDED").containsEntry("summary_status", allowedText ? "PENDING" : "EMPTY")
                .containsEntry("summary_completed_at", null).containsEntry("summary_error_code", null)
                .containsEntry("title", null).containsEntry("topic", null).containsEntry("summary", null);
        now(NOW.plusSeconds(20));

        var response = home(browser, child);

        assertOk(response);
        assertAvailability(response, true, null);
        assertThat(object(response, "$.data")).containsEntry("activeConversationId", null);
        assertThat(businessRows()).isEqualTo(before);
        var next = start(browser, child);
        assertThat(next).isNotEqualTo(previous);
        assertThat(conversation(previous)).isEqualTo(oldRow);
        assertThat(link(browser, previous)).isEqualTo(oldLink);
        assertThat(object(home(browser, child), "$.data")).containsEntry("activeConversationId", next.toString());
        assertCounts(2, allowedText ? 1 : 0, 2);
    }

    @ParameterizedTest
    @ValueSource(strings = {"00:00:00", "07:59:59"})
    void outsideHoursWinOverClosingEvenWhenCleanupFinishesIt(String time) throws Exception {
        var browser = authenticated();
        var child = child(browser.accountId(), JOINED);
        now(MIDNIGHT.minusSeconds(30));
        var conversation = start(browser, child);
        var pending = accept(browser, child, conversation, MIDNIGHT.minusSeconds(27));
        var boundary = MIDNIGHT.minusSeconds(20);
        end(browser, child, conversation, boundary);
        now(OffsetDateTime.parse("2026-10-04T" + time + "+09:00"));

        var response = home(browser, child);

        assertOk(response);
        assertAvailability(response, false, "OUTSIDE_SERVICE_HOURS");
        assertThat(object(response, "$.data")).containsEntry("activeConversationId", null);
        assertThat(object(response, "$.data.availability")).containsEntry("nextOpensAt", "2026-10-04T08:00:00+09:00");
        assertThat(conversation(conversation)).containsEntry("end_reason", "MANUAL")
                .containsEntry("status", time.equals("00:00:00") ? "CLOSING" : "ENDED");
        assertThat(time("SELECT end_requested_at FROM conversations WHERE id = ?", conversation)).isEqualTo(boundary.toInstant());
        assertThat(time("SELECT processing_deadline_at FROM conversation_turns WHERE id = ?", pending.turn().turnId()))
                .isEqualTo(pending.processingDeadlineAt().toInstant());
    }

    @ParameterizedTest
    @CsvSource({"ACTIVE,false", "ACTIVE,true", "CLOSING,true"})
    void previousDatesUnendedRowsUseTheExistingCoordinatorAndRecoveryNeverExtends(String state, boolean processing)
            throws Exception {
        var browser = authenticated();
        var child = child(browser.accountId(), JOINED);
        var started = MIDNIGHT.minusDays(1).minusSeconds(30);
        now(started);
        var conversation = start(browser, child);
        Acceptance pending = processing ? accept(browser, child, conversation, started.plusSeconds(3)) : null;
        // 실제 종료 조정기가 미완료 발화를 기다리는 CLOSING을 준비한다.
        if (state.equals("CLOSING")) {
            end(browser, child, conversation, started.plusSeconds(10));
        }
        assertThat(conversation(conversation)).containsEntry("status", state);
        var boundAt = link(browser, conversation).get("bound_at");
        now(NOW);

        var response = home(browser, child);

        assertOk(response);
        assertAvailability(response, true, null);
        assertThat(object(response, "$.data")).containsEntry("activeConversationId", null);
        assertThat(conversation(conversation)).containsEntry("status", "ENDED").containsEntry("summary_status", "EMPTY");
        var boundary = state.equals("ACTIVE") ? MIDNIGHT.minusDays(1) : started.plusSeconds(10);
        assertThat(time("SELECT end_requested_at FROM conversations WHERE id = ?", conversation)).isEqualTo(boundary.toInstant());
        assertThat(conversation(conversation)).containsEntry("end_reason", state.equals("ACTIVE") ? "MIDNIGHT" : "MANUAL");
        assertThat(link(browser, conversation)).containsEntry("bound_at", boundAt);
        if (processing) {
            assertThat(turn(Objects.requireNonNull(pending).turn().turnId())).containsEntry("status", "FAILED")
                    .containsEntry("error_code", "AI_TIMEOUT");
        }
        var cleaned = businessRows();
        var receiptUntil = time("SELECT end_recovery_until FROM conversation_session_links WHERE conversation_id = ?", conversation);
        var endedAt = time("SELECT ended_at FROM conversations WHERE id = ?", conversation);
        assertThat(receiptUntil).isEqualTo(endedAt.plusSeconds(600));
        now(NOW.plusSeconds(30));
        assertOk(home(browser, child));
        var newcomer = authenticated(browser.accountId());
        assertOk(home(newcomer, child));
        assertThat(businessRows()).isEqualTo(cleaned);
    }

    @ParameterizedTest
    @ValueSource(longs = {-1, 0, 1})
    void closingDeadlineEqualityPreservesTerminalResultsAndTheOriginalBoundary(long microseconds) throws Exception {
        var browser = authenticated();
        var child = child(browser.accountId(), JOINED);
        now(NOW.minusMinutes(2));
        var conversation = start(browser, child);
        var succeeded = terminal(browser, child, conversation, NOW.minusSeconds(100), true);
        var failed = terminal(browser, child, conversation, NOW.minusSeconds(90), false);
        var pending = accept(browser, child, conversation, NOW.minusSeconds(60));
        var succeededBefore = turn(succeeded.turn().turnId());
        var failedBefore = turn(failed.turn().turnId());
        var boundary = NOW.minusSeconds(10);
        end(browser, child, conversation, boundary);
        var originalLink = link(browser, conversation);
        now(NOW.plusNanos(microseconds * 1_000));

        var response = home(browser, child);

        assertOk(response);
        boolean expired = microseconds >= 0;
        assertAvailability(response, expired, expired ? null : "CONVERSATION_CLOSING");
        assertThat(turn(pending.turn().turnId())).containsEntry("status", expired ? "FAILED" : "PROCESSING")
                .containsEntry("error_code", expired ? "AI_TIMEOUT" : null);
        assertThat(time("SELECT processing_deadline_at FROM conversation_turns WHERE id = ?", pending.turn().turnId()))
                .isEqualTo(pending.processingDeadlineAt().toInstant());
        assertThat(turn(succeeded.turn().turnId())).isEqualTo(succeededBefore);
        assertThat(turn(failed.turn().turnId())).isEqualTo(failedBefore);
        assertThat(time("SELECT end_requested_at FROM conversations WHERE id = ?", conversation)).isEqualTo(boundary.toInstant());
        assertThat(conversation(conversation)).containsEntry("end_reason", "MANUAL")
                .containsEntry("summary_status", expired ? "PENDING" : "NOT_STARTED");
        assertThat(link(browser, conversation)).containsEntry("bound_at", originalLink.get("bound_at"));
        var beforeRepeat = businessRows();
        assertOk(home(browser, child));
        assertThat(businessRows()).isEqualTo(beforeRepeat);
    }

    @ParameterizedTest
    @ValueSource(longs = {-1, 0, 1})
    void activeTurnTimeoutDoesNotEndTheConversationOrMoveItsDeadline(long microseconds) throws Exception {
        var browser = authenticated();
        var child = child(browser.accountId(), JOINED);
        now(NOW.minusMinutes(2));
        var conversation = start(browser, child);
        var pending = accept(browser, child, conversation, NOW.minusSeconds(60));
        var originalLink = link(browser, conversation);
        now(NOW.plusNanos(microseconds * 1_000));

        var response = home(browser, child);

        assertOk(response);
        assertAvailability(response, true, null);
        assertThat(object(response, "$.data")).containsEntry("activeConversationId", conversation.toString());
        assertThat(conversation(conversation)).containsEntry("status", "ACTIVE").containsEntry("summary_status", "NOT_STARTED")
                .containsEntry("end_requested_at", null).containsEntry("ended_at", null);
        assertThat(turn(pending.turn().turnId())).containsEntry("status", microseconds < 0 ? "PROCESSING" : "FAILED")
                .containsEntry("error_code", microseconds < 0 ? null : "AI_TIMEOUT");
        assertThat(time("SELECT processing_deadline_at FROM conversation_turns WHERE id = ?", pending.turn().turnId()))
                .isEqualTo(pending.processingDeadlineAt().toInstant());
        assertThat(link(browser, conversation)).isEqualTo(originalLink);
    }

    /** 최초 조회 이후의 자녀·세션 삭제와 정상 HEAD에서 실제 전송 바이트를 확인한다. */
    @ParameterizedTest
    @CsvSource({"UNCHANGED,200", "CHILD_DELETED,404", "SESSION_DELETED,401"})
    void realHeadReturnsNoBodyAfterTheFinalRecheck(String change, int status) throws Exception {
        var browser = authenticated();
        var child = child(browser.accountId(), JOINED);
        var pause = responseGate.pauseNext();
        try (var socket = new Socket("localhost", port)) {
            socket.setSoTimeout((int) Duration.ofSeconds(20).toMillis());
            var request = "HEAD /api/v1/children/" + child + "/home HTTP/1.1\r\n"
                    + "Host: localhost:" + port + "\r\n"
                    + "Cookie: " + browser.cookie().getName() + "=" + browser.cookie().getValue() + "\r\n"
                    + "X-Request-ID: client-controlled\r\n"
                    + "Connection: close\r\n\r\n";
            try {
                socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
                assertThat(pause.ready.await(10, TimeUnit.SECONDS)).as("초기 Home Tx 커밋 후 응답 대기").isTrue();
                if (change.equals("CHILD_DELETED")) {
                    assertThat(jdbc.update("DELETE FROM children WHERE id = ?", child)).isEqualTo(1);
                } else if (change.equals("SESSION_DELETED")) {
                    sessions.deleteById(browser.sessionId());
                }
            } finally {
                pause.resume.countDown();
            }

            // HEAD 본문을 해석하지 않는 HTTP 클라이언트 대신 연결이 닫힐 때까지 읽는다.
            var response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
            var message = response.split("\r\n\r\n", 2);
            assertThat(message.length).isEqualTo(2);
            assertThat(message[0].lines().findFirst().orElseThrow()).startsWith("HTTP/1.1 " + status + " ");
            assertThat(message[1]).as("실제 HEAD 응답 본문").isEmpty();
            var headers = message[0].lines().skip(1).toList();
            assertThat(headers).contains("Cache-Control: no-store", "Vary: Origin", "X-Content-Type-Options: nosniff");
            assertThat(headers).anyMatch(line -> line.matches("(?i)x-request-id: [a-f0-9-]{36}"));
            if (status != 401) {
                assertThat(headers).anyMatch(line -> line.matches("(?i)content-length: [1-9][0-9]*"));
            }
            if (status >= 400) {
                assertThat(headers.stream().noneMatch(line -> line.startsWith("Set-Cookie: JSESSIONID=")
                        && !line.contains("Max-Age=0"))).as("실패한 HEAD의 세션 갱신 쿠키").isTrue();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"GET", "HEAD"})
    void rechecksHomeAfterCookieRenewalLookup(String method) throws Exception {
        var browser = authenticated();
        var child = child(browser.accountId(), JOINED);
        var conversation = start(browser, child);
        var call = HttpRequest.newBuilder(homeRequest(browser, child), (name, _) -> !name.equalsIgnoreCase("Origin"))
                .method(method, HttpRequest.BodyPublishers.noBody()).build();
        var response = CookieRenewalGate.send(sessions, browser.sessionId(), call,
                _ -> end(browser, child, conversation, NOW.plusSeconds(10)));

        assertThat(response.statusCode()).isEqualTo(200);
        var latest = home(browser, child);
        assertOk(latest);
        assertThat(object(latest, "$.data")).containsEntry("activeConversationId", null);
        if ("HEAD".equals(method)) {
            assertThat(response.body()).isEmpty();
            assertThat(response.headers().firstValueAsLong("Content-Length").orElseThrow())
                    .isEqualTo(latest.body().getBytes(StandardCharsets.UTF_8).length);
        } else {
            assertThat(response.body()).isEqualTo(latest.body()).doesNotContain(conversation.toString());
        }
    }

    /** 최초 조회가 성공한 GET도 자녀 삭제 후에는 공통 404 JSON만 전송한다. */
    @Test
    void getReturnsTheExistingNotFoundErrorWhenTheChildIsDeletedAfterLookup() throws Exception {
        var browser = authenticated();
        var child = child(browser.accountId(), JOINED);

        var response = racedHome(browser, child,
                () -> assertThat(jdbc.update("DELETE FROM children WHERE id = ?", child)).isEqualTo(1));

        assertError(response, 404, "RESOURCE_NOT_FOUND");
        assertNoRenewalCookie(response);
    }

    @ParameterizedTest
    @ValueSource(strings = {"MIDNIGHT", "CLOSING", "ENDED", "LINK_REMOVED", "REVOKED", "EXPIRED", "VERSION",
            "FRAMEWORK_SESSION_DELETED", "FRAMEWORK_SESSION_EXPIRED"})
    void realHttpRechecksChangesCommittedAfterTheInitialHomeTransaction(String change) throws Exception {
        var browser = authenticated();
        var child = child(browser.accountId(), JOINED);
        var conversation = start(browser, child);
        if (change.equals("CLOSING")) {
            accept(browser, child, conversation, NOW.plusSeconds(1));
        }
        var response = racedHome(browser, child, () -> {
            switch (change) {
                case "MIDNIGHT" -> now(MIDNIGHT);
                case "CLOSING", "ENDED" -> end(browser, child, conversation, NOW.plusSeconds(10));
                case "LINK_REMOVED" -> jdbc.update("DELETE FROM conversation_session_links WHERE session_security_id = ? AND conversation_id = ?",
                        browser.contextId(), conversation);
                case "REVOKED" -> security.revokeCurrentContext(browser.accountId(), browser.contextId());
                case "EXPIRED" -> jdbc.update("""
                        UPDATE session_security SET created_at = clock_timestamp() - INTERVAL '2 hours',
                            expires_at = clock_timestamp() - INTERVAL '1 hour' WHERE id = ?
                        """, browser.contextId());
                case "VERSION" -> jdbc.update("UPDATE accounts SET session_version = session_version + 1 WHERE id = ?", browser.accountId());
                case "FRAMEWORK_SESSION_EXPIRED" -> expireFrameworkSession(browser);
                default -> sessions.deleteById(browser.sessionId());
            }
        });

        if (List.of("REVOKED", "EXPIRED", "VERSION", "FRAMEWORK_SESSION_DELETED", "FRAMEWORK_SESSION_EXPIRED").contains(change)) {
            assertError(response, 401, "AUTHENTICATION_REQUIRED");
            assertNoRenewalCookie(response);
        } else {
            assertOk(response);
            var reason = change.equals("MIDNIGHT") ? "OUTSIDE_SERVICE_HOURS" : change.equals("CLOSING") ? "CONVERSATION_CLOSING" : null;
            assertAvailability(response, reason == null, reason);
            assertThat(object(response, "$.data")).containsEntry("activeConversationId", null);
            assertThat(response.body()).doesNotContain(conversation.toString());
        }
        assertCounts(1, change.equals("CLOSING") ? 1 : 0, change.equals("LINK_REMOVED") ? 0 : 1);
    }

    @ParameterizedTest
    @CsvSource({"DEADLINE,DELETED", "MIDNIGHT,DELETED", "DEADLINE,EXPIRED", "MIDNIGHT,EXPIRED",
            "DEADLINE,REPLACED", "MIDNIGHT,REPLACED"})
    void invalidStoredSessionPreventsBusinessCleanupAfterTheInitialHomeTransaction(String boundary, String invalidation)
            throws Exception {
        var fixture = prepareHomeRecheck(boundary);
        var afterInitial = new AtomicReference<Map<String, List<Map<String, Object>>>>();

        var response = racedHome(fixture.browser(), fixture.child(), () -> {
            // 최초 조회가 끝난 뒤의 모든 업무 컬럼을 기준으로 재조회의 추가 쓰기만 검출한다.
            afterInitial.set(businessRows());
            assertThat(turn(fixture.pending().turn().turnId())).containsEntry("status", "PROCESSING")
                    .containsEntry("completed_at", null).containsEntry("error_code", null);
            assertThat(conversation(fixture.conversation())).containsEntry("status", "ACTIVE");
            invalidateStoredSession(fixture.browser(), invalidation);
            now(fixture.recheckAt());
            assertThat(businessRows()).isEqualTo(afterInitial.get());
        });

        assertError(response, 401, "AUTHENTICATION_REQUIRED");
        assertNoRenewalCookie(response);
        assertThat(response.body()).doesNotContain(fixture.conversation().toString(), fixture.pending().turn().turnId().toString());
        assertThat(businessRows()).isEqualTo(afterInitial.get());
        assertCounts(1, 1, 1);
    }

    @ParameterizedTest
    @CsvSource({"DEADLINE,SPRING_SESSION", "MIDNIGHT,SPRING_SESSION",
            "DEADLINE,SPRING_SESSION_ATTRIBUTES", "MIDNIGHT,SPRING_SESSION_ATTRIBUTES",
            "DEADLINE,session_security", "MIDNIGHT,session_security"})
    void authenticationLookupFailurePreventsBusinessCleanupAfterTheInitialHomeTransaction(String boundary, String table)
            throws Exception {
        var fixture = prepareHomeRecheck(boundary);
        var afterInitial = new AtomicReference<Map<String, List<Map<String, Object>>>>();
        HttpResponse<String> response;
        try {
            response = racedHome(fixture.browser(), fixture.child(), () -> {
                afterInitial.set(businessRows());
                assertThat(turn(fixture.pending().turn().turnId())).containsEntry("status", "PROCESSING");
                // 독립 Testcontainers DB에서 실제 조회를 실패시키고 업무 테이블은 건드리지 않는다.
                jdbc.execute("ALTER TABLE " + table + " RENAME TO unavailable_home_recheck_store");
                now(fixture.recheckAt());
                assertThat(businessRows()).isEqualTo(afterInitial.get());
            });
        } finally {
            jdbc.execute("ALTER TABLE IF EXISTS unavailable_home_recheck_store RENAME TO " + table);
        }

        assertError(response, 503, "AUTH_STATE_UNAVAILABLE");
        assertNoRenewalCookie(response);
        assertThat(response.body()).doesNotContain(fixture.conversation().toString(), fixture.pending().turn().turnId().toString(),
                "unavailable_home_recheck_store");
        assertThat(businessRows()).isEqualTo(afterInitial.get());
        assertCounts(1, 1, 1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"DEADLINE", "MIDNIGHT", "MIDNIGHT_PENDING"})
    void validStoredSessionStillCommitsTheRequiredCleanupDuringTheResponseRecheck(String boundary) throws Exception {
        var fixture = prepareHomeRecheck(boundary);
        var afterInitial = new AtomicReference<Map<String, List<Map<String, Object>>>>();
        var response = racedHome(fixture.browser(), fixture.child(), () -> {
            afterInitial.set(businessRows());
            assertThat(turn(fixture.pending().turn().turnId())).containsEntry("status", "PROCESSING");
            assertThat(conversation(fixture.conversation())).containsEntry("status", "ACTIVE");
            now(fixture.recheckAt());
        });

        assertOk(response);
        assertThat(object(response, "$")).containsOnlyKeys("data");
        assertThat(object(response, "$.data")).containsOnlyKeys("child", "greeting", "joinedAt", "daysTogether",
                "activeConversationId", "menus", "availability");
        boolean midnight = !boundary.equals("DEADLINE");
        assertAvailability(response, !midnight, midnight ? "OUTSIDE_SERVICE_HOURS" : null);
        assertMenus(response, !midnight);
        assertThat(object(response, "$.data")).containsEntry("activeConversationId", midnight ? null : fixture.conversation().toString());
        assertThat(response.headers().allValues("Set-Cookie").stream().filter(value -> value.startsWith("JSESSIONID="))
                .map(MockCookie::parse).filter(cookie -> cookie.getMaxAge() == 31536000)).hasSize(1);

        // 허용된 정리 컬럼만 기대값에 반영해 deadline·종료 사유·복구 기한을 포함한 전체 행을 비교한다.
        var expected = new LinkedHashMap<>(Objects.requireNonNull(afterInitial.get()));
        if (!boundary.equals("MIDNIGHT_PENDING")) {
            var expectedTurn = new LinkedHashMap<>(expected.get("turns").getFirst());
            expectedTurn.put("status", "FAILED");
            expectedTurn.put("error_code", "AI_TIMEOUT");
            expectedTurn.put("completed_at", java.sql.Timestamp.from(fixture.recheckAt().toInstant()));
            expected.put("turns", List.of(expectedTurn));
        }
        if (midnight) {
            var expectedConversation = new LinkedHashMap<>(expected.get("conversations").getFirst());
            expectedConversation.put("status", boundary.equals("MIDNIGHT_PENDING") ? "CLOSING" : "ENDED");
            expectedConversation.put("end_requested_at", java.sql.Timestamp.from(MIDNIGHT.toInstant()));
            expectedConversation.put("end_reason", "MIDNIGHT");
            if (boundary.equals("MIDNIGHT")) {
                expectedConversation.put("ended_at", java.sql.Timestamp.from(MIDNIGHT.toInstant()));
                expectedConversation.put("summary_status", "EMPTY");
                var expectedLink = new LinkedHashMap<>(expected.get("links").getFirst());
                expectedLink.put("end_recovery_until", java.sql.Timestamp.from(MIDNIGHT.plusSeconds(600).toInstant()));
                expected.put("links", List.of(expectedLink));
            }
            expected.put("conversations", List.of(expectedConversation));
        }
        assertThat(businessRows()).isEqualTo(expected);
        assertCounts(1, 1, 1);
    }

    @Test
    void rejectedMidnightRecheckPreservesCleanupAlreadyCommittedByTheInitialHomeTransaction() throws Exception {
        var fixture = prepareHomeRecheck("MIDNIGHT_ALREADY_EXPIRED");
        var beforeRequest = businessRows();
        assertThat(turn(fixture.pending().turn().turnId())).containsEntry("status", "PROCESSING");
        var afterInitial = new AtomicReference<Map<String, List<Map<String, Object>>>>();

        var response = racedHome(fixture.browser(), fixture.child(), () -> {
            afterInitial.set(businessRows());
            // 최초 조회가 커밋한 발화 만료는 유지하되, 실패한 재조회가 자정 종료를 추가하면 안 된다.
            assertThat(turn(fixture.pending().turn().turnId())).containsEntry("status", "FAILED").containsEntry("error_code", "AI_TIMEOUT");
            assertThat(time("SELECT completed_at FROM conversation_turns WHERE id = ?", fixture.pending().turn().turnId()))
                    .isEqualTo(fixture.initialAt().toInstant());
            assertThat(afterInitial.get().get("turns")).isNotEqualTo(beforeRequest.get("turns"));
            assertThat(afterInitial.get().get("conversations")).isEqualTo(beforeRequest.get("conversations"));
            assertThat(afterInitial.get().get("links")).isEqualTo(beforeRequest.get("links"));
            sessions.deleteById(fixture.browser().sessionId());
            now(MIDNIGHT);
            assertThat(businessRows()).isEqualTo(afterInitial.get());
        });

        assertError(response, 401, "AUTHENTICATION_REQUIRED");
        assertNoRenewalCookie(response);
        assertThat(businessRows()).isEqualTo(afterInitial.get());
        assertThat(conversation(fixture.conversation())).containsEntry("status", "ACTIVE")
                .containsEntry("end_requested_at", null).containsEntry("end_reason", null).containsEntry("ended_at", null);
    }

    @Test
    void aSuccessfulResultCommittedBeforeDeadlineIsNotOverwrittenByHomeAtDeadline() throws Exception {
        var browser = authenticated();
        var child = child(browser.accountId(), JOINED);
        now(NOW.minusMinutes(2));
        var conversation = start(browser, child);
        var pending = accept(browser, child, conversation, NOW.minusSeconds(60));
        now(NOW.minusNanos(1_000));
        var terminal = new AtomicReference<Map<String, Object>>();

        var response = racedHome(browser, child, () -> {
            var allowed = new AllowedTextPolicy().select(TextVisibility.VISIBLE, true, true, "[test] 허용 결과");
            assertThat(results.succeed(pending.completionPermit().orElseThrow(), allowed, null).changed()).isTrue();
            terminal.set(turn(pending.turn().turnId()));
            now(NOW);
        });

        assertOk(response);
        assertThat(turn(pending.turn().turnId())).isEqualTo(terminal.get()).containsEntry("status", "SUCCEEDED");
        assertThat(response.body()).doesNotContain("[test] 허용 결과");
        assertThat(time("SELECT processing_deadline_at FROM conversation_turns WHERE id = ?", pending.turn().turnId()))
                .isEqualTo(pending.processingDeadlineAt().toInstant());
    }

    @Test
    void aLateResultCannotReplaceTheTimeoutCommittedByHome() throws Exception {
        var browser = authenticated();
        var child = child(browser.accountId(), JOINED);
        now(NOW.minusMinutes(2));
        var conversation = start(browser, child);
        var pending = accept(browser, child, conversation, NOW.minusSeconds(60));
        now(NOW);
        assertOk(home(browser, child));
        var timedOut = turn(pending.turn().turnId());
        now(NOW.plusSeconds(1));

        assertThat(results.succeed(pending.completionPermit().orElseThrow(), null, null).changed()).isFalse();
        assertThat(turn(pending.turn().turnId())).isEqualTo(timedOut).containsEntry("status", "FAILED")
                .containsEntry("error_code", "AI_TIMEOUT");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void homeChecksStoredSessionBeforeNotFoundAfterChildLockWait(boolean deleteSession) throws Exception {
        var browser = authenticated();
        var child = child(browser.accountId(), JOINED);
        var pending = new TransactionTemplate(transactions).execute(_ -> {
            jdbc.queryForList("SELECT id FROM children WHERE id = ? FOR UPDATE", UUID.class, child);
            int blocker = Objects.requireNonNull(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
            var waiting = client.sendAsync(homeRequest(browser, child), HttpResponse.BodyHandlers.ofString());
            awaitDatabaseWait(blocker);
            assertThat(jdbc.update("DELETE FROM children WHERE id = ?", child)).isEqualTo(1);
            if (deleteSession) {
                sessions.deleteById(browser.sessionId());
            }
            return waiting;
        });

        var response = Objects.requireNonNull(pending).get(20, TimeUnit.SECONDS);
        assertError(response, deleteSession ? 401 : 404, deleteSession ? "AUTHENTICATION_REQUIRED" : "RESOURCE_NOT_FOUND");
        assertNoRenewalCookie(response);
    }

    @ParameterizedTest
    @ValueSource(strings = {"MIDNIGHT", "REVOKED"})
    void homeRechecksTimeAndAuthenticationAfterAnActualAccountLockWait(String change) throws Exception {
        var browser = authenticated();
        var child = child(browser.accountId(), JOINED);
        now(MIDNIGHT.minusSeconds(30));
        var conversation = start(browser, child);
        var before = businessRows();
        var pending = new TransactionTemplate(transactions).execute(_ -> {
            jdbc.queryForList("SELECT id FROM accounts WHERE id = ? FOR UPDATE", UUID.class, browser.accountId());
            int blocker = Objects.requireNonNull(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
            var waiting = client.sendAsync(homeRequest(browser, child), HttpResponse.BodyHandlers.ofString());
            awaitDatabaseWait(blocker);
            if (change.equals("MIDNIGHT")) {
                now(MIDNIGHT);
            } else {
                assertThat(security.revokeCurrentContext(browser.accountId(), browser.contextId())).isTrue();
            }
            return waiting;
        });

        var response = Objects.requireNonNull(pending).get(20, TimeUnit.SECONDS);

        if (change.equals("REVOKED")) {
            assertError(response, 401, "AUTHENTICATION_REQUIRED");
            assertThat(businessRows()).isEqualTo(before);
        } else {
            assertOk(response);
            assertAvailability(response, false, "OUTSIDE_SERVICE_HOURS");
            assertThat(conversation(conversation)).containsEntry("status", "ENDED").containsEntry("end_reason", "MIDNIGHT");
        }
    }

    @Test
    void concurrentHomeRequestsFinishClosingOnceAndPreserveBothExistingRecoveryBindings() throws Exception {
        var first = authenticated();
        var child = child(first.accountId(), JOINED);
        now(NOW.minusMinutes(2));
        var conversation = start(first, child);
        var second = authenticated(first.accountId());
        // 미구현 resume API를 추가하지 않고, 이전에 연결된 다른 로그인 문맥을 합성 fixture로 준비한다.
        jdbc.update("INSERT INTO conversation_session_links (session_security_id, conversation_id, bound_at) VALUES (?, ?, ?)",
                second.contextId(), conversation, NOW.minusSeconds(110));
        var firstBoundAt = link(first, conversation).get("bound_at");
        var secondBoundAt = link(second, conversation).get("bound_at");
        accept(first, child, conversation, NOW.minusSeconds(60));
        end(first, child, conversation, NOW.minusSeconds(10));
        now(NOW);

        var a = client.sendAsync(homeRequest(first, child), HttpResponse.BodyHandlers.ofString());
        var b = client.sendAsync(homeRequest(second, child), HttpResponse.BodyHandlers.ofString());
        assertOk(a.get(20, TimeUnit.SECONDS));
        assertOk(b.get(20, TimeUnit.SECONDS));

        assertThat(conversation(conversation)).containsEntry("status", "ENDED").containsEntry("summary_status", "EMPTY");
        assertThat(time("SELECT ended_at FROM conversations WHERE id = ?", conversation)).isEqualTo(NOW.toInstant());
        assertThat(link(first, conversation)).containsEntry("bound_at", firstBoundAt);
        assertThat(link(second, conversation)).containsEntry("bound_at", secondBoundAt);
        for (var browser : List.of(first, second)) {
            assertThat(time("SELECT end_recovery_until FROM conversation_session_links WHERE session_security_id = ?", browser.contextId()))
                    .isEqualTo(NOW.plusSeconds(600).toInstant());
        }
        var completed = businessRows();
        now(NOW.plusSeconds(15));
        assertOk(home(first, child));
        assertOk(home(second, child));
        assertThat(businessRows()).isEqualTo(completed);
        assertCounts(1, 1, 2);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void authenticationStoreFailureIs503EvenAfterTheInitialHomeBodyExists(boolean delayed) throws Exception {
        var browser = authenticated();
        var child = child(browser.accountId(), JOINED);
        start(browser, child);
        var before = businessRows();
        // Testcontainers의 독립 DB에서만 실패를 주입하고 어떤 결과에서도 스키마 이름을 복원한다.
        try {
            HttpResponse<String> response;
            if (delayed) {
                response = racedHome(browser, child,
                        () -> jdbc.execute("ALTER TABLE session_security RENAME TO unavailable_home_session_security"));
            } else {
                jdbc.execute("ALTER TABLE session_security RENAME TO unavailable_home_session_security");
                response = home(browser, child);
            }
            assertError(response, 503, "AUTH_STATE_UNAVAILABLE");
            assertNoRenewalCookie(response);
        } finally {
            jdbc.execute("ALTER TABLE unavailable_home_session_security RENAME TO session_security");
        }
        assertThat(businessRows()).isEqualTo(before);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void conversationStoreFailureIs500RatherThanAuthenticationFailure(boolean delayed) throws Exception {
        var browser = authenticated();
        var child = child(browser.accountId(), JOINED);
        start(browser, child);
        var before = businessRows();
        try {
            HttpResponse<String> response;
            if (delayed) {
                response = racedHome(browser, child,
                        () -> jdbc.execute("ALTER TABLE conversations RENAME TO unavailable_home_conversations"));
            } else {
                jdbc.execute("ALTER TABLE conversations RENAME TO unavailable_home_conversations");
                response = home(browser, child);
            }
            assertError(response, 500, "INTERNAL_ERROR");
        } finally {
            jdbc.execute("ALTER TABLE unavailable_home_conversations RENAME TO conversations");
        }
        assertThat(businessRows()).isEqualTo(before);
    }

    @Test
    void recoveryWriteFailureRollsBackTimeoutAndClosureTogether() throws Exception {
        var browser = authenticated();
        var child = child(browser.accountId(), JOINED);
        now(NOW.minusMinutes(2));
        var conversation = start(browser, child);
        accept(browser, child, conversation, NOW.minusSeconds(60));
        end(browser, child, conversation, NOW.minusSeconds(10));
        var before = businessRows();
        now(NOW);
        jdbc.execute("ALTER TABLE conversation_session_links RENAME COLUMN end_recovery_until TO unavailable_home_recovery_until");
        try {
            assertError(home(browser, child), 500, "INTERNAL_ERROR");
        } finally {
            jdbc.execute("ALTER TABLE conversation_session_links RENAME COLUMN unavailable_home_recovery_until TO end_recovery_until");
        }
        assertThat(businessRows()).isEqualTo(before);
    }

    @Test
    void theExistingGlobalBudgetReturns429BeforeAnyBusinessCleanup() throws Exception {
        var browser = authenticated();
        var child = child(browser.accountId(), JOINED);
        assertOk(home(browser, child));
        var before = businessRows();
        jdbc.update("""
                UPDATE auth_rate_limits SET attempt_count = 300, window_started_at = clock_timestamp(),
                    expires_at = clock_timestamp() + INTERVAL '60 seconds', blocked_until = NULL WHERE action = 'API_IP'
                """);

        var response = home(browser, child);

        assertError(response, 429, "RATE_LIMITED");
        assertThat(Long.parseLong(response.headers().firstValue("Retry-After").orElseThrow())).isBetween(1L, 60L);
        assertThat(businessRows()).isEqualTo(before);
    }

    /** 초기 만료 시점보다 늦은 최종 시각까지의 만료를 두 HTTP 조회 경로에서 검사한다. */
    @ParameterizedTest
    @CsvSource({"false,true,-1", "false,true,0", "false,true,1", "true,true,-1", "true,true,0", "true,true,1",
            "false,false,0", "true,false,0"})
    void finalHomeTimeAlsoDeterminesActiveTurnExpiration(boolean recheck, boolean linked, long microseconds) throws Exception {
        var deadline = NOW.plusNanos(123_456_000);
        var fixture = prepareFinalTimeFixture(false, deadline);
        if (!linked) {
            jdbc.update("DELETE FROM conversation_session_links WHERE conversation_id = ?", fixture.conversation());
        }
        var terminalBefore = terminalRows(fixture.conversation());
        var expectedAt = deadline.plusNanos(microseconds * 1_000);
        Runnable advance = () -> {
            var reads = new AtomicInteger();
            homeClock.set(() -> reads.getAndIncrement() < 2 ? fixture.initialAt() : expectedAt);
        };
        if (!recheck) {
            advance.run();
        }
        var response = racedHome(fixture.browser(), fixture.child(), () -> {
            if (recheck) {
                advance.run();
            } else {
                assertExpirationAt(fixture, expectedAt);
            }
        });

        assertOk(response);
        assertExpirationAt(fixture, expectedAt);
        assertThat(conversation(fixture.conversation())).containsEntry("status", "ACTIVE").containsEntry("ended_at", null);
        assertThat(object(response, "$.data")).containsEntry("activeConversationId", linked ? fixture.conversation().toString() : null);
        assertThat(terminalRows(fixture.conversation()).stream().filter(row -> !row.get("id").equals(fixture.pending().turn().turnId())).toList())
                .isEqualTo(terminalBefore);
        assertThat(OffsetDateTime.parse(JsonPath.read(response.body(), "$.data.availability.serverTime")))
                .isEqualTo(expectedAt.truncatedTo(ChronoUnit.SECONDS));
    }

    /** 실제 발화·연결 잠금 대기 중 deadline 또는 자정에 도달시킨다. */
    @ParameterizedTest
    @CsvSource({"false,TURN,ACTIVE,DEADLINE", "true,TURN,ACTIVE,DEADLINE",
            "false,LINK,ACTIVE,DEADLINE", "true,LINK,ACTIVE,DEADLINE",
            "false,TURN,CLOSING,DEADLINE", "true,TURN,CLOSING,DEADLINE",
            "false,LINK,ACTIVE,MIDNIGHT", "true,LINK,ACTIVE,MIDNIGHT"})
    void lockWaitExpirationUsesTheSameHomeCutoff(boolean recheck, String lock, String state, String boundary) throws Exception {
        var deadline = boundary.equals("MIDNIGHT") ? MIDNIGHT : NOW.plusNanos(123_456_000);
        var fixture = prepareFinalTimeFixture(state.equals("CLOSING"), deadline);
        var pause = recheck ? responseGate.pauseNext() : null;
        var pending = new AtomicReference<CompletableFuture<HttpResponse<String>>>();
        try {
            if (pause != null) {
                pending.set(client.sendAsync(homeRequest(fixture.browser(), fixture.child()), HttpResponse.BodyHandlers.ofString()));
                assertThat(pause.ready.await(10, TimeUnit.SECONDS)).isTrue();
            }
            new TransactionTemplate(transactions).executeWithoutResult(_ -> {
                lockHomeRow(fixture, lock, fixture.browser().contextId());
                int blocker = Objects.requireNonNull(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                if (pause != null) {
                    pause.resume.countDown();
                } else {
                    pending.set(client.sendAsync(homeRequest(fixture.browser(), fixture.child()), HttpResponse.BodyHandlers.ofString()));
                }
                awaitDatabaseWait(blocker);
                now(deadline);
            });
            var response = Objects.requireNonNull(pending.get()).get(20, TimeUnit.SECONDS);
            assertOk(response);
            assertExpirationAt(fixture, deadline);
            boolean ended = state.equals("CLOSING") || boundary.equals("MIDNIGHT");
            assertThat(conversation(fixture.conversation())).containsEntry("status", ended ? "ENDED" : "ACTIVE");
            assertThat(object(response, "$.data")).containsEntry("activeConversationId", ended ? null : fixture.conversation().toString());
            assertAvailability(response, !boundary.equals("MIDNIGHT"), boundary.equals("MIDNIGHT") ? "OUTSIDE_SERVICE_HOURS" : null);
            var settled = businessRows();
            assertOk(home(fixture.browser(), fixture.child()));
            assertThat(businessRows()).isEqualTo(settled);
        } finally {
            if (pause != null) {
                pause.resume.countDown();
            }
        }
    }

    /** 마지막 인증 검사 중 경계를 지나도 정리와 맞춘 업무 판정 시각을 바꾸지 않는다. */
    @ParameterizedTest
    @CsvSource({"false,false,DEADLINE", "true,false,DEADLINE", "false,true,DEADLINE", "true,true,DEADLINE",
            "false,false,MIDNIGHT", "true,false,MIDNIGHT", "false,true,MIDNIGHT", "true,true,MIDNIGHT"})
    void finalAuthenticationDoesNotAdvanceTheBusinessCutoff(boolean recheck, boolean closing, String boundary) throws Exception {
        // 경계 전후 1마이크로초 차이를 유지하면서 초 정밀도 응답에서도 두 시각을 구분한다.
        var deadline = boundary.equals("MIDNIGHT") ? MIDNIGHT : NOW.plusSeconds(1);
        var fixture = prepareFinalTimeFixture(closing, deadline);
        var armed = new AtomicBoolean(!recheck);
        var settled = new AtomicBoolean();
        var advanced = new AtomicBoolean();
        new TransactionTemplate(transactions).executeWithoutResult(_ -> doAnswer(invocation -> {
            var result = invocation.callRealMethod();
            if (armed.get()) {
                settled.set(true);
            }
            return result;
        }).when(expiration).expireProcessing(any(), any()));
        AuthenticatedSessionService target = AopTestUtils.getUltimateTargetObject(authentication);
        doAnswer(invocation -> {
            invocation.callRealMethod();
            if (armed.get() && settled.compareAndSet(true, false)) {
                advanced.set(true);
                armed.set(false);
                now(deadline.plusNanos(1_000));
            }
            // 마지막 인증은 경계 이후 시각을 반환해 업무 판정 시각 덮어쓰기를 검출한다.
            return homeClock.get().get();
        }).when(target).requireCurrentStoredSessionCheckedAt(any(), any());

        var pause = responseGate.pauseNext();
        var pending = client.sendAsync(homeRequest(fixture.browser(), fixture.child()), HttpResponse.BodyHandlers.ofString());
        try {
            assertThat(pause.ready.await(10, TimeUnit.SECONDS)).isTrue();
            assertExpirationAt(fixture, fixture.initialAt());
            if (recheck) {
                armed.set(true);
            } else {
                assertThat(advanced.get()).isTrue();
                assertThat(pause.home.get().availability().serverTime()).isEqualTo(fixture.initialAt().truncatedTo(ChronoUnit.SECONDS));
                assertThat(pause.home.get().availability().serviceDate()).isEqualTo(fixture.initialAt().toLocalDate());
                assertThat(pause.home.get().daysTogether()).isEqualTo(3);
            }
        } finally {
            pause.resume.countDown();
        }
        var response = pending.get(20, TimeUnit.SECONDS);
        assertOk(response);
        assertThat(advanced.get()).isTrue();
        if (recheck) {
            assertExpirationAt(fixture, fixture.initialAt());
            assertThat(OffsetDateTime.parse(JsonPath.read(response.body(), "$.data.availability.serverTime")))
                    .isEqualTo(fixture.initialAt().truncatedTo(ChronoUnit.SECONDS));
            assertThat(object(response, "$.data")).containsEntry("daysTogether", 3)
                    .containsEntry("activeConversationId", closing ? null : fixture.conversation().toString());
            assertAvailability(response, !closing, closing ? "CONVERSATION_CLOSING" : null);
        }
    }

    /** 반환 시각을 조작하지 않고 마지막 인증을 다음 실제 DB 초까지 지연해 두 조회의 업무 시각 보존을 확인한다. */
    @Test
    void realFinalAuthenticationTimeDoesNotReplaceEitherHomeBusinessTime() throws Exception {
        var browser = authenticated();
        var child = child(browser.accountId(), JOINED);
        var observed = new java.util.concurrent.CopyOnWriteArrayList<OffsetDateTime>();
        var calls = new AtomicInteger();
        AuthenticatedSessionService target = AopTestUtils.getUltimateTargetObject(authentication);
        doAnswer(invocation -> {
            int call = calls.getAndIncrement();
            if (call % 3 == 2) {
                var boundary = observed.get(call - 1).truncatedTo(ChronoUnit.SECONDS).plusSeconds(1);
                long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (jdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).isBefore(boundary)) {
                    if (System.nanoTime() > until) {
                        throw new AssertionError("실제 DB 초 경계를 확인하지 못했습니다.");
                    }
                    Thread.yield();
                }
            }
            var checkedAt = (OffsetDateTime) invocation.callRealMethod();
            observed.add(checkedAt);
            return checkedAt;
        }).when(target).requireCurrentStoredSessionCheckedAt(any(), any());

        var pause = responseGate.pauseNext();
        var pending = client.sendAsync(homeRequest(browser, child), HttpResponse.BodyHandlers.ofString());
        try {
            assertThat(pause.ready.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(observed).hasSize(3);
            assertThat(pause.home.get().availability().serverTime().toInstant())
                    .isEqualTo(observed.get(1).truncatedTo(ChronoUnit.SECONDS).toInstant())
                    .isBefore(observed.get(2).truncatedTo(ChronoUnit.SECONDS).toInstant());
        } finally {
            pause.resume.countDown();
        }
        var response = pending.get(10, TimeUnit.SECONDS);
        assertOk(response);
        assertThat(observed).hasSize(6);
        var serverTime = OffsetDateTime.parse(JsonPath.read(response.body(), "$.data.availability.serverTime"));
        assertThat(serverTime.toInstant()).isEqualTo(observed.get(4).truncatedTo(ChronoUnit.SECONDS).toInstant())
                .isBefore(observed.get(5).truncatedTo(ChronoUnit.SECONDS).toInstant());
    }

    /** 동시에 한 PROCESSING만 만들고 나머지 terminal 행은 보존 검증용으로 준비한다. */
    private HomeRecheck prepareFinalTimeFixture(boolean closing, OffsetDateTime deadline) throws Exception {
        var browser = authenticated();
        var child = child(browser.accountId(), JOINED);
        now(deadline.minusMinutes(4));
        var conversation = start(browser, child);
        terminal(browser, child, conversation, deadline.minusSeconds(150), true);
        terminal(browser, child, conversation, deadline.minusSeconds(140), false);
        var pending = accept(browser, child, conversation, deadline.minusSeconds(60));
        assertThat(pending.processingDeadlineAt()).isEqualTo(deadline);
        if (closing) {
            end(browser, child, conversation, deadline.minusSeconds(10));
        }
        now(deadline.minusNanos(1_000));
        return new HomeRecheck(browser, child, conversation, pending, deadline.minusNanos(1_000), deadline);
    }

    /** 응답의 초 정밀도 대신 내부 시각과 PostgreSQL 저장값으로 deadline 경계를 검증한다. */
    private void assertExpirationAt(HomeRecheck fixture, OffsetDateTime cutoff) {
        boolean expired = !cutoff.isBefore(fixture.pending().processingDeadlineAt());
        assertThat(turn(fixture.pending().turn().turnId())).containsEntry("status", expired ? "FAILED" : "PROCESSING")
                .containsEntry("error_code", expired ? "AI_TIMEOUT" : null);
        assertThat(time("SELECT processing_deadline_at FROM conversation_turns WHERE id = ?", fixture.pending().turn().turnId()))
                .isEqualTo(fixture.pending().processingDeadlineAt().toInstant());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM conversation_turns WHERE conversation_id = ? AND status = 'PROCESSING' AND processing_deadline_at <= ?",
                Integer.class, fixture.conversation(), cutoff)).isZero();
        if (expired) {
            assertThat(time("SELECT completed_at FROM conversation_turns WHERE id = ?", fixture.pending().turn().turnId())).isEqualTo(cutoff.toInstant());
        }
    }

    private List<Map<String, Object>> terminalRows(UUID conversation) {
        return jdbc.queryForList("SELECT * FROM conversation_turns WHERE conversation_id = ? AND status <> 'PROCESSING' ORDER BY sequence", conversation);
    }

    /** 최초 조회 전후와 재조회 경계를 분리하며 발화 기한은 실제 수락 서비스가 계산하게 한다. */
    private HomeRecheck prepareHomeRecheck(String boundary) throws Exception {
        var browser = authenticated();
        var child = child(browser.accountId(), JOINED);
        var at = boundary.equals("DEADLINE") ? NOW : MIDNIGHT;
        now(at.minusMinutes(2));
        var conversation = start(browser, child);
        long secondsBefore = switch (boundary) {
            case "MIDNIGHT_PENDING" -> 27;
            case "MIDNIGHT_ALREADY_EXPIRED" -> 61;
            default -> 60;
        };
        var pending = accept(browser, child, conversation, at.minusSeconds(secondsBefore));
        var initialAt = at.minusNanos(1_000);
        var recheckAt = boundary.equals("DEADLINE") ? pending.processingDeadlineAt().plusNanos(1_000) : MIDNIGHT;
        now(initialAt);
        return new HomeRecheck(browser, child, conversation, pending, initialAt, recheckAt);
    }

    /** 최초 조회와 재조회 모두 실제 행 잠금 대기 중 저장 세션만 무효화한다. */
    @ParameterizedTest
    @CsvSource({
            "false,ACCOUNT,DEADLINE,DELETED", "false,CONTEXT,DEADLINE,DELETED",
            "false,CHILD,DEADLINE,DELETED", "false,CONVERSATION,MIDNIGHT,DELETED",
            "false,TURN,DEADLINE,DELETED", "false,LINK,DEADLINE,DELETED",
            "true,ACCOUNT,DEADLINE,DELETED", "true,CONTEXT,MIDNIGHT,DELETED",
            "true,CHILD,DEADLINE,DELETED", "true,CONVERSATION,MIDNIGHT,DELETED",
            "true,TURN,DEADLINE,DELETED", "true,LINK,DEADLINE,DELETED",
            "true,CLOSURE_TURN,MIDNIGHT,DELETED", "true,CLOSURE_LINK,MIDNIGHT,DELETED",
            "false,TURN,MIDNIGHT,EXPIRED", "true,CLOSURE_LINK,MIDNIGHT,EXPIRED",
            "true,CLOSURE_LINK,MIDNIGHT,REPLACED", "true,CLOSURE_LINK,MIDNIGHT,STORE_FAILED",
            "true,ACCOUNT,MIDNIGHT_ALREADY_EXPIRED,DELETED",
            "true,TURN,DEADLINE,VALID", "true,CLOSURE_LINK,MIDNIGHT,VALID"})
    void storedSessionIsRecheckedAfterActualBusinessLockWait(boolean recheck, String lock, String boundary,
            String invalidation) throws Exception {
        var fixture = prepareHomeRecheck(boundary);
        // 교체할 문맥 생성은 Home의 계정 잠금을 얻기 전에 끝낸다.
        var replacement = invalidation.equals("REPLACED") ? security.createLoginContext(fixture.browser().accountId(), null) : null;
        UUID lockedContext = fixture.browser().contextId();
        if (lock.equals("CLOSURE_LINK")) {
            lockedContext = security.createLoginContext(fixture.browser().accountId(), null).securityContextId();
            jdbc.update("INSERT INTO conversation_session_links (session_security_id, conversation_id, bound_at) VALUES (?, ?, ?)",
                    lockedContext, fixture.conversation(), fixture.initialAt().minusSeconds(10));
        }
        var pause = recheck ? responseGate.pauseNext() : null;
        var pending = new AtomicReference<CompletableFuture<HttpResponse<String>>>();
        var beforeRequest = businessRows();
        Map<String, List<Map<String, Object>>> afterInitial;
        HttpResponse<String> response;
        try {
            if (pause != null) {
                pending.set(client.sendAsync(homeRequest(fixture.browser(), fixture.child()), HttpResponse.BodyHandlers.ofString()));
                assertThat(pause.ready.await(10, TimeUnit.SECONDS)).isTrue();
            }
            afterInitial = businessRows();
            if (boundary.equals("MIDNIGHT_ALREADY_EXPIRED")) {
                assertThat(afterInitial.get("turns")).isNotEqualTo(beforeRequest.get("turns"));
            }
            var context = lockedContext;
            new TransactionTemplate(transactions).executeWithoutResult(_ -> {
                lockHomeRow(fixture, lock, context);
                int blocker = Objects.requireNonNull(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                // 조정기 내부 또는 연결 대기에 진입할 때는 그 앞의 정리도 실제 실행시킨다.
                if (lock.startsWith("CLOSURE_") || lock.equals("LINK")) {
                    now(fixture.recheckAt());
                }
                if (pause != null) {
                    pause.resume.countDown();
                } else {
                    pending.set(client.sendAsync(homeRequest(fixture.browser(), fixture.child()), HttpResponse.BodyHandlers.ofString()));
                }
                awaitDatabaseWait(blocker);
                if (invalidation.equals("STORE_FAILED")) {
                    // 같은 Tx의 테이블 읽기 잠금과 DDL을 충돌시키지 않고 실제 역직렬화 장애를 만든다.
                    jdbc.update("""
                            UPDATE SPRING_SESSION_ATTRIBUTES SET ATTRIBUTE_BYTES = decode('00', 'hex')
                            WHERE SESSION_PRIMARY_ID = (SELECT PRIMARY_ID FROM SPRING_SESSION WHERE SESSION_ID = ?)
                              AND ATTRIBUTE_NAME = 'SPRING_SECURITY_CONTEXT'
                            """, fixture.browser().sessionId());
                } else if (replacement != null) {
                    // 이미 준비한 문맥으로 저장 속성만 바꾸며 업무 문맥은 폐기하지 않는다.
                    Session stored = sessions.findById(fixture.browser().sessionId());
                    assertThat(stored).isNotNull();
                    stored.setAttribute("securityContextId", replacement.securityContextId());
                } else if (!invalidation.equals("VALID")) {
                    invalidateStoredSession(fixture.browser(), invalidation);
                }
                assertThat(security.isCurrentContext(fixture.browser().accountId(), fixture.browser().contextId())).isTrue();
                now(fixture.recheckAt());
            });
            response = Objects.requireNonNull(pending.get()).get(20, TimeUnit.SECONDS);
        } finally {
            if (pause != null) {
                pause.resume.countDown();
            }
        }
        if (invalidation.equals("VALID")) {
            assertOk(response);
            assertThat(turn(fixture.pending().turn().turnId())).containsEntry("status", "FAILED");
            assertThat(conversation(fixture.conversation())).containsEntry("status", boundary.equals("MIDNIGHT") ? "ENDED" : "ACTIVE");
        } else {
            assertError(response, invalidation.equals("STORE_FAILED") ? 503 : 401,
                    invalidation.equals("STORE_FAILED") ? "AUTH_STATE_UNAVAILABLE" : "AUTHENTICATION_REQUIRED");
            assertNoRenewalCookie(response);
            assertThat(response.body()).doesNotContain(fixture.browser().sessionId(), fixture.conversation().toString());
            assertThat(businessRows()).isEqualTo(afterInitial);
        }
    }

    /** 대상 행을 테스트 측에서 먼저 보유하여 HTTP 처리의 실제 잠금 대기를 만든다. */
    private void lockHomeRow(HomeRecheck fixture, String lock, UUID context) {
        String sql = switch (lock) {
            case "ACCOUNT" -> "SELECT id FROM accounts WHERE id = ? FOR UPDATE";
            case "CONTEXT" -> "SELECT id FROM session_security WHERE id = ? FOR UPDATE";
            case "CHILD" -> "SELECT id FROM children WHERE id = ? FOR UPDATE";
            case "CONVERSATION" -> "SELECT id FROM conversations WHERE id = ? FOR UPDATE";
            case "TURN", "CLOSURE_TURN" -> "SELECT id FROM conversation_turns WHERE id = ? FOR UPDATE";
            case "LINK", "CLOSURE_LINK" -> "SELECT session_security_id FROM conversation_session_links WHERE session_security_id = ? FOR UPDATE";
            default -> throw new IllegalArgumentException("Unknown lock fixture");
        };
        UUID id = switch (lock) {
            case "ACCOUNT" -> fixture.browser().accountId();
            case "CONTEXT" -> fixture.browser().contextId();
            case "CHILD" -> fixture.child();
            case "CONVERSATION" -> fixture.conversation();
            case "TURN", "CLOSURE_TURN" -> fixture.pending().turn().turnId();
            default -> context;
        };
        assertThat(jdbc.queryForList(sql, UUID.class, id)).hasSize(1);
    }

    /** 풀의 모든 커넥션을 보유한 Home 요청도 검증용 추가 대여 없이 완료해야 한다. */
    @Test
    void concurrentHomeTransactionsValidateSessionsWithTheEntirePoolOccupied() throws Exception {
        int count = dataSource.getMaximumPoolSize();
        var requests = new ArrayList<HttpRequest>();
        for (int index = 0; index < count; index++) {
            var browser = authenticated();
            requests.add(homeRequest(browser, child(browser.accountId(), JOINED)));
        }
        var ready = new CountDownLatch(count);
        var resume = new CountDownLatch(1);
        // MANDATORY 메서드의 spy 설정도 실제 프록시의 Tx 전제 안에서 수행한다.
        new TransactionTemplate(transactions).executeWithoutResult(_ -> doAnswer(invocation -> {
            var result = invocation.callRealMethod();
            ready.countDown();
            if (!resume.await(10, TimeUnit.SECONDS)) {
                throw new AssertionError("동시 Home 업무 트랜잭션 대기가 끝나지 않았습니다.");
            }
            return result;
        }).when(conversations).findUnendedForUpdate(any()));
        var pending = requests.stream().map(request -> client.sendAsync(request, HttpResponse.BodyHandlers.ofString())).toList();
        try {
            assertThat(ready.await(10, TimeUnit.SECONDS)).as("모든 풀 커넥션을 Home 업무 Tx가 보유").isTrue();
            assertThat(dataSource.getHikariPoolMXBean().getActiveConnections()).isEqualTo(count);
        } finally {
            resume.countDown();
        }
        for (var response : pending) {
            assertOk(response.get(20, TimeUnit.SECONDS));
        }
        assertCounts(0, 0, 0);
    }

    /** 조정기의 종료·복구 기록 이후 실패도 Home의 같은 Tx 전체를 되돌린다. */
    @Test
    void finalStoredSessionFailureRollsBackCompletedClosureAndRecoveryButNotNativeDeletion() throws Exception {
        var fixture = prepareHomeRecheck("MIDNIGHT");
        var snapshot = new AtomicReference<Map<String, List<Map<String, Object>>>>();
        doAnswer(invocation -> {
            var result = invocation.callRealMethod();
            assertThat(conversation(fixture.conversation())).containsEntry("status", "ENDED");
            assertThat(link(fixture.browser(), fixture.conversation()).get("end_recovery_until")).isNotNull();
            sessions.deleteById(fixture.browser().sessionId());
            return result;
        }).when(closure).reconcile(any(), any(), any(), any(), any(Runnable.class));
        var response = racedHome(fixture.browser(), fixture.child(), () -> {
            snapshot.set(businessRows());
            now(MIDNIGHT);
        });

        assertError(response, 401, "AUTHENTICATION_REQUIRED");
        assertNoRenewalCookie(response);
        assertThat(businessRows()).isEqualTo(snapshot.get());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM SPRING_SESSION WHERE SESSION_ID = ?",
                Integer.class, fixture.browser().sessionId())).isZero();
    }

    /** 요청 캐시의 문맥을 유효하게 둔 채 JDBC 저장 세션만 삭제·만료·교체한다. */
    private void invalidateStoredSession(Browser browser, String invalidation) {
        switch (invalidation) {
            case "DELETED" -> sessions.deleteById(browser.sessionId());
            case "EXPIRED" -> expireFrameworkSession(browser);
            case "REPLACED" -> {
                var replacement = security.createLoginContext(browser.accountId(), null);
                Session stored = sessions.findById(browser.sessionId());
                assertThat(stored).isNotNull();
                // immediate flush 설정으로 저장된 문맥만 바꾸며 기존 요청·업무 문맥은 폐기하지 않는다.
                stored.setAttribute("securityContextId", replacement.securityContextId());
                Session reloaded = sessions.findById(browser.sessionId());
                assertThat(reloaded).isNotNull();
                assertThat(reloaded.<UUID>getAttribute("securityContextId")).isEqualTo(replacement.securityContextId());
                assertThat(security.isCurrentContext(browser.accountId(), browser.contextId())).isTrue();
                assertThat(security.isCurrentContext(browser.accountId(), replacement.securityContextId())).isTrue();
            }
            default -> throw new IllegalArgumentException("Unknown invalidation fixture");
        }
    }

    /** 응답 준비 후에만 변경을 커밋하며 sleep이나 운영 서비스 mock으로 순서를 대신하지 않는다. */
    private HttpResponse<String> racedHome(Browser browser, UUID child, Runnable change) throws Exception {
        var pause = responseGate.pauseNext();
        var pending = client.sendAsync(homeRequest(browser, child), HttpResponse.BodyHandlers.ofString());
        try {
            assertThat(pause.ready.await(10, TimeUnit.SECONDS)).as("초기 Home Tx 커밋 후 응답 대기").isTrue();
            change.run();
        } finally {
            pause.resume.countDown();
        }
        return pending.get(20, TimeUnit.SECONDS);
    }

    /** 실제 PostgreSQL 잠금 대기자를 확인한 다음에만 경계나 자격을 바꾼다. */
    private void awaitDatabaseWait(int blocker) {
        long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < limit) {
            jdbc.execute("SELECT pg_stat_clear_snapshot()");
            if (Boolean.TRUE.equals(jdbc.queryForObject("""
                    SELECT EXISTS (SELECT 1 FROM pg_stat_activity WHERE ? = ANY(pg_blocking_pids(pid)))
                    """, Boolean.class, blocker))) {
                return;
            }
            Thread.yield();
        }
        throw new AssertionError("HTTP 요청의 실제 DB 잠금 대기를 확인하지 못했습니다.");
    }

    private Browser authenticated() {
        var account = UUID.randomUUID();
        jdbc.update("INSERT INTO accounts (id, email) VALUES (?, ?)", account, account + "@example.invalid");
        return authenticated(account);
    }

    /** 업무 로그인 문맥과 물리 Spring Session을 모두 실제 저장소에 보관한다. */
    private Browser authenticated(UUID account) {
        var current = security.createLoginContext(account, null);
        var authentication = SecurityContextHolder.createEmptyContext();
        authentication.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(account.toString(), null,
                List.of(new SimpleGrantedAuthority("ROLE_USER"))));
        var stored = savedSession(sessions, session -> {
            session.setMaxInactiveInterval(Duration.ofSeconds(-1));
            session.setAttribute("accountId", account);
            session.setAttribute("securityContextId", current.securityContextId());
            session.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY, authentication);
        });
        var cookieResponse = new MockHttpServletResponse();
        cookies.writeCookieValue(new CookieSerializer.CookieValue(new MockHttpServletRequest(), cookieResponse, stored.getId()));
        Cookie cookie = MockCookie.parse(Objects.requireNonNull(cookieResponse.getHeader("Set-Cookie")));
        return new Browser(account, current.securityContextId(), stored.getId(), cookie);
    }

    // JdbcSession의 비공개 구현 타입 대신 기존 JDBC 계약 테스트와 같은 Session 경계를 사용한다.
    private static <S extends Session> Session savedSession(SessionRepository<S> repository, Consumer<Session> configure) {
        S session = repository.createSession();
        configure.accept(session);
        repository.save(session);
        return session;
    }

    /** 대화 시계 spy와 무관하게 실제 JDBC 세션의 유휴 만료를 재현한다. */
    private void expireFrameworkSession(Browser browser) {
        long accessedAt = java.time.Instant.now().minusSeconds(60).toEpochMilli();
        jdbc.update("""
                UPDATE SPRING_SESSION SET MAX_INACTIVE_INTERVAL = 1, LAST_ACCESS_TIME = ?, EXPIRY_TIME = ?
                WHERE SESSION_ID = ?
                """, accessedAt, accessedAt + 1_000, browser.sessionId());
    }

    /** 승인 전 운영 캐릭터 목록을 바꾸지 않고 제약을 만족하는 합성 아이만 DB에 준비한다. */
    private UUID child(UUID account, OffsetDateTime joined) {
        var child = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO children (id, account_id, name, nickname, birth_date, gender, character_id, created_at)
                VALUES (?, ?, '가나', '별이', DATE '2020-05-12', 'FEMALE', 'test-character', ?)
                """, child, account, joined);
        return child;
    }

    /** 시작은 기존 공개 API와 실제 CSRF 발급을 사용한다. */
    private UUID start(Browser browser, UUID child) throws Exception {
        var csrf = send(request("/api/v1/auth/csrf", browser).GET().build());
        assertThat(csrf.statusCode()).isEqualTo(200);
        var token = JsonPath.<String>read(csrf.body(), "$.token");
        var csrfCookie = csrf.headers().allValues("Set-Cookie").stream().filter(value -> value.startsWith("XSRF-TOKEN="))
                .findFirst().map(MockCookie::parse).orElseThrow();
        var call = request("/api/v1/children/" + child + "/conversations", null)
                .header("Cookie", browser.cookie().getName() + "=" + browser.cookie().getValue()
                        + "; XSRF-TOKEN=" + csrfCookie.getValue())
                .header("X-XSRF-TOKEN", token).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"clientRequestId\":\"" + UUID.randomUUID() + "\"}")).build();
        var response = send(call);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        return UUID.fromString(JsonPath.read(response.body(), "$.data.conversationId"));
    }

    private Acceptance accept(Browser browser, UUID child, UUID conversation, OffsetDateTime createdAt) {
        now(createdAt);
        return acceptance.accept(new AuthenticatedSession(browser.accountId(), browser.contextId()), child, conversation,
                UUID.randomUUID(), "synthetic-test-audio".getBytes(StandardCharsets.UTF_8));
    }

    private Acceptance terminal(Browser browser, UUID child, UUID conversation, OffsetDateTime createdAt, boolean success) {
        var accepted = accept(browser, child, conversation, createdAt);
        now(createdAt.plusSeconds(1));
        var visible = new AllowedTextPolicy().select(TextVisibility.VISIBLE, true, true, "[test] 허용 결과");
        if (success) {
            results.succeed(accepted.completionPermit().orElseThrow(), visible, null);
        } else {
            results.fail(accepted.completionPermit().orElseThrow(), "AI_UPSTREAM_FAILED", visible, null);
        }
        return accepted;
    }

    private void end(Browser browser, UUID child, UUID conversation, OffsetDateTime at) {
        now(at);
        closure.reconcile(browser.accountId(), child, conversation, Trigger.REQUEST_END);
    }

    private void now(OffsetDateTime at) {
        homeClock.set(() -> at);
        doReturn(at).when(conversations).currentTime();
    }

    private HttpResponse<String> home(Browser browser, UUID child) throws Exception {
        return send(homeRequest(browser, child));
    }

    private HttpRequest homeRequest(Browser browser, UUID child) {
        return request("/api/v1/children/" + child + "/home", browser).GET().build();
    }

    private HttpRequest.Builder request(String path, Browser browser) {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).timeout(Duration.ofSeconds(20))
                .header("Origin", "http://localhost:5173").header("X-Request-ID", "client-controlled");
        if (browser != null) {
            request.header("Cookie", browser.cookie().getName() + "=" + browser.cookie().getValue());
        }
        return request;
    }

    private HttpResponse<String> send(HttpRequest request) throws Exception {
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    /** Spring Session 갱신과 별도 요청 예산은 제외하고 Home 업무 테이블만 비교한다. */
    private Map<String, List<Map<String, Object>>> businessRows() {
        return Map.of("conversations", jdbc.queryForList("SELECT * FROM conversations ORDER BY id"),
                "turns", jdbc.queryForList("SELECT * FROM conversation_turns ORDER BY id"),
                "links", jdbc.queryForList("SELECT * FROM conversation_session_links ORDER BY session_security_id, conversation_id"));
    }

    private Map<String, Object> conversation(UUID id) {
        return jdbc.queryForMap("SELECT * FROM conversations WHERE id = ?", id);
    }

    private Map<String, Object> turn(UUID id) {
        return jdbc.queryForMap("SELECT * FROM conversation_turns WHERE id = ?", id);
    }

    private Map<String, Object> link(Browser browser, UUID conversation) {
        return jdbc.queryForMap("SELECT * FROM conversation_session_links WHERE session_security_id = ? AND conversation_id = ?",
                browser.contextId(), conversation);
    }

    private java.time.Instant time(String sql, UUID id) {
        return Objects.requireNonNull(jdbc.queryForObject(sql, OffsetDateTime.class, id)).toInstant();
    }

    private void assertCounts(int conversations, int turns, int links) {
        assertThat(jdbc.queryForObject("SELECT count(*) FROM conversations", Integer.class)).isEqualTo(conversations);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM conversation_turns", Integer.class)).isEqualTo(turns);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM conversation_session_links", Integer.class)).isEqualTo(links);
    }

    private Map<String, Object> object(HttpResponse<String> response, String path) {
        return JsonPath.read(response.body(), path);
    }

    private void assertOk(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertHeaders(response);
    }

    private void assertAvailability(HttpResponse<String> response, boolean canEnter, String reason) {
        assertThat(object(response, "$.data.availability")).containsEntry("canEnter", canEnter).containsEntry("reason", reason);
    }

    private void assertMenus(HttpResponse<String> response, boolean canEnter) {
        assertThat(object(response, "$.data").get("menus")).isEqualTo(List.of(
                Map.of("code", "TALK", "status", canEnter ? "AVAILABLE" : "UNAVAILABLE"),
                Map.of("code", "PLAY", "status", "COMING_SOON")));
    }

    private void assertError(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(object(response, "$")).containsOnlyKeys("error");
        assertThat(object(response, "$.error")).containsOnlyKeys("code", "message", "requestId", "fields")
                .containsEntry("code", code).containsEntry("requestId", response.headers().firstValue("X-Request-ID").orElseThrow());
        assertThat(response.body()).doesNotContain("\"data\"");
        assertHeaders(response);
    }

    private void assertHeaders(HttpResponse<String> response) {
        var id = response.headers().firstValue("X-Request-ID").orElseThrow();
        assertThat(UUID.fromString(id).toString()).isEqualTo(id).isNotEqualTo("client-controlled");
        assertThat(response.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
        assertThat(response.headers().firstValue("Access-Control-Allow-Origin")).contains("http://localhost:5173");
        assertThat(response.headers().firstValue("Access-Control-Allow-Credentials")).contains("true");
        response.headers().firstValueAsLong("Content-Length").ifPresent(length ->
                assertThat(length).isEqualTo(response.body().getBytes(StandardCharsets.UTF_8).length));
    }

    private void assertNoRenewalCookie(HttpResponse<String> response) {
        assertThat(response.headers().allValues("Set-Cookie"))
                .noneMatch(value -> value.startsWith("JSESSIONID=") && !value.contains("Max-Age=0"));
    }

    /** 별도 nested 테스트 문맥에서만 풀을 계측하며 기존 fixture와 실제 두 Home Tx를 재사용한다. */
    @Nested
    @Import(SqlCounts.SqlConfiguration.class)
    class SqlCounts {
        @MockitoSpyBean private HikariDataSource measuredDataSource;
        @Autowired private com.dodamdodam.backend.conversation.infrastructure.TurnProcessingProperties turnProperties;
        @Autowired private HomeSqlRecorder recorder;

        @TestConfiguration(proxyBeanMethods = false)
        static class SqlConfiguration {
            @org.springframework.context.annotation.Bean
            HomeSqlRecorder homeSqlRecorder() {
                return new HomeSqlRecorder();
            }
        }

        @ParameterizedTest
        @CsvSource({"EMPTY,15,15,3", "ACTIVE_LINKED,22,22,4", "ACTIVE_UNLINKED,22,22,4",
                "ACTIVE_EXPIRED,22,22,4", "CLOSING_PENDING,25,25,4", "CLOSING_EXPIRED,33,15,5",
                "MIDNIGHT,35,15,5"})
        void countsActualSqlWithoutCachingAuthenticationOrEitherHomeLookup(
                String scenario, long initialDataSql, long recheckDataSql, long initialStoredReads) throws Exception {
            var browser = authenticated();
            var child = child(browser.accountId(), JOINED);
            var at = scenario.equals("MIDNIGHT") ? MIDNIGHT : NOW;
            if (!scenario.equals("EMPTY")) {
                now(at.minusMinutes(2));
                var conversation = start(browser, child);
                if (scenario.equals("ACTIVE_UNLINKED")) {
                    jdbc.update("DELETE FROM conversation_session_links WHERE conversation_id = ?", conversation);
                }
                if (scenario.equals("ACTIVE_EXPIRED") || scenario.startsWith("CLOSING") || scenario.equals("MIDNIGHT")) {
                    var timeout = turnProperties.processingTimeout();
                    accept(browser, child, conversation, at.minus(scenario.equals("CLOSING_PENDING") ? timeout.dividedBy(2) : timeout));
                    if (scenario.startsWith("CLOSING")) {
                        end(browser, child, conversation, at.minusNanos(1_000));
                    }
                }
            }
            now(at);
            // 조정기 시계도 실제 SQL을 실행한 후 반환 시각만 고정해 계측 누락을 막는다.
            doAnswer(invocation -> {
                invocation.callRealMethod();
                return at;
            }).when(conversations).currentTime();
            doAnswer(invocation -> recorder.wrap((java.sql.Connection) invocation.callRealMethod()))
                    .when(measuredDataSource).getConnection();
            new TransactionTemplate(transactions).executeWithoutResult(_ -> doAnswer(invocation -> {
                recorder.enterHome();
                try {
                    return invocation.callRealMethod();
                } finally {
                    recorder.leaveHome();
                }
            }).when(homes).getHome(any(), any(), any()));

            HttpResponse<String> response;
            recorder.start();
            try {
                response = home(browser, child);
            } finally {
                recorder.stop();
            }
            assertOk(response);
            assertThat(recorder.homeCalls()).isEqualTo(2);
            assertThat(recorder.counts("INITIAL").dataStatements()).isEqualTo(initialDataSql);
            assertThat(recorder.counts("RECHECK").dataStatements()).isEqualTo(recheckDataSql);
            assertThat(recorder.counts("INITIAL").session()).isEqualTo(initialStoredReads);
            for (var phase : List.of("INITIAL", "RECHECK")) {
                assertThat(recorder.occurrences(phase, "SELECT ID FROM SESSION_SECURITY WHERE")).isEqualTo(1);
                assertThat(recorder.occurrences(phase, "SHOW TRANSACTION ISOLATION LEVEL"))
                        .isEqualTo(recorder.counts(phase).session());
            }
            if (scenario.startsWith("ACTIVE")) {
                for (var phase : List.of("INITIAL", "RECHECK")) {
                    assertThat(recorder.occurrences(phase, "SELECT ID FROM ACCOUNTS WHERE")).isEqualTo(1);
                    assertThat(recorder.occurrences(phase, "CLOCK_TIMESTAMP() AS CHECKED_AT")).isEqualTo(9);
                    assertThat(recorder.occurrences(phase, "SELECT CLOCK_TIMESTAMP()")).isZero();
                }
            }
            // 외곽 세션 갱신의 부수 SQL은 고정하지 않고 실측 합계만 보고한다.
            var first = recorder.counts("INITIAL");
            var second = recorder.counts("RECHECK");
            var outside = recorder.counts("OUTSIDE");
            System.out.printf("HOME_SQL %s initial=%s recheck=%s outside=%s http=%d%n", scenario,
                    first, second, outside, first.total() + second.total() + outside.total());
        }

    }

    private record Browser(UUID accountId, UUID contextId, String sessionId, Cookie cookie) { }

    private record HomeRecheck(Browser browser, UUID child, UUID conversation, Acceptance pending,
                               OffsetDateTime initialAt, OffsetDateTime recheckAt) { }

    static class Pause {
        final CountDownLatch ready = new CountDownLatch(1);
        final CountDownLatch resume = new CountDownLatch(1);
        final AtomicReference<ChildHome> home = new AtomicReference<>();
    }

    /** 기존 대화 HTTP 테스트와 같은 응답 게이트이며 Home Controller에만 적용한다. */
    @TestConfiguration(proxyBeanMethods = false)
    @ControllerAdvice(assignableTypes = ChildHomeController.class)
    @NullMarked
    static class ResponseGate implements ResponseBodyAdvice<Object> {
        private final AtomicReference<@Nullable Pause> next = new AtomicReference<>();
        private final JsonMapper json;

        ResponseGate(JsonMapper json) {
            this.json = json;
        }

        Pause pauseNext() {
            var pause = new Pause();
            assertThat(next.compareAndSet(null, pause)).isTrue();
            return pause;
        }

        void reset() {
            var pause = next.getAndSet(null);
            if (pause != null) {
                pause.resume.countDown();
            }
        }

        @Override
        public boolean supports(MethodParameter returnType, Class<? extends HttpMessageConverter<?>> converterType) {
            return true;
        }

        @Override
        public @Nullable Object beforeBodyWrite(@Nullable Object body, MethodParameter returnType, MediaType contentType,
                Class<? extends HttpMessageConverter<?>> converterType, ServerHttpRequest request, ServerHttpResponse response) {
            var pause = body instanceof Map<?, ?> data && data.containsKey("data") ? next.getAndSet(null) : null;
            if (pause != null) {
                pause.home.set((ChildHome) ((Map<?, ?>) body).get("data"));
                pause.ready.countDown();
                try {
                    if (!pause.resume.await(15, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("홈 응답 경합 대기가 끝나지 않았습니다.");
                    }
                } catch (InterruptedException failure) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(failure);
                }
                response.getHeaders().setContentLength(json.writeValueAsBytes(body).length);
            }
            return body;
        }
    }
}
