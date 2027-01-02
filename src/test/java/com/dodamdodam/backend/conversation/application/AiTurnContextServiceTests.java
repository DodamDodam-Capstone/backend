package com.dodamdodam.backend.conversation.application;

import com.dodamdodam.backend.TestcontainersConfiguration;
import com.dodamdodam.backend.auth.session.SessionSecurityRepository;
import com.dodamdodam.backend.child.infrastructure.ChildRepository;
import com.dodamdodam.backend.conversation.dto.AiTurnMetadata;
import com.dodamdodam.backend.conversation.dto.AiTurnRequest;
import com.dodamdodam.backend.conversation.infrastructure.ConversationRepository;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;

@SpringBootTest(properties = "spring.session.jdbc.cleanup-cron=-")
@Import(TestcontainersConfiguration.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Timeout(30)
class AiTurnContextServiceTests {

    private static final OffsetDateTime STARTED_AT = OffsetDateTime.parse("2026-10-03T12:00:00+09:00");
    private static final OffsetDateTime ACCEPTED_AT = STARTED_AT.plusHours(2).plusNanos(123_456_000);
    private static final byte[] AUDIO = {0x1a, 0x45, (byte) 0xdf, (byte) 0xa3};

    @Autowired private AiTurnContextService context;
    @Autowired private AiTurnGateway gateway;
    @Autowired private TurnAcceptanceService acceptance;
    @Autowired private SessionSecurityRepository security;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactions;
    @MockitoSpyBean private ChildRepository children;
    @MockitoSpyBean private ConversationRepository conversations;

    @BeforeEach
    void setClock() {
        doReturn(ACCEPTED_AT).when(conversations).currentTime();
    }

    @Test
    void readsLatestEligibleSummariesAndIndependentlyAllowedFieldsBeforeAcceptedSequence() {
        var child = child();
        var otherChild = child();
        var older = ended(child.id(), STARTED_AT.minusHours(2));
        ready(older, "오래된 요약");
        ready(ended(child.id(), STARTED_AT.minusHours(1)), "세 번째");
        var tiedAt = STARTED_AT.minusMinutes(30);
        ready(ended(child.id(), UUID.fromString("00000000-0000-0000-0000-000000000001"), tiedAt), "동률 낮음");
        ready(ended(child.id(), UUID.fromString("00000000-0000-0000-0000-000000000002"), tiedAt), "동률 높음");
        ended(child.id(), STARTED_AT.minusMinutes(15));
        ready(ended(child.id(), STARTED_AT.minusMinutes(10)), " ");
        ready(ended(child.id(), STARTED_AT.plusMinutes(10)), "이후 세션");
        ready(ended(otherChild.id(), STARTED_AT.minusMinutes(5)), "다른 아이");
        var conversationId = conversation(child.id(), STARTED_AT);
        history(older, 1, "SUCCEEDED", "VISIBLE", "지난 세션 원문", "OMITTED", null);
        history(conversationId, 4, "SUCCEEDED", "OMITTED", null, "REDACTED", "[답변 가공문]");
        history(conversationId, 2, "FAILED", "VISIBLE", "실패 발화의 허용 원문", "OMITTED", null);
        history(conversationId, 7, "FAILED", "OMITTED", null, "OMITTED", null);
        history(conversationId, 1, "SUCCEEDED", "REDACTED", "[아이 가공문]", "VISIBLE", "허용 답변");
        jdbc.update("UPDATE children SET interests = ARRAY['축구'], personalization_document = '허용 문서' WHERE id = ?", child.id());

        var requestKey = UUID.randomUUID();
        var accepted = accept(child, conversationId, requestKey);
        history(conversationId, 9, "SUCCEEDED", "VISIBLE", "이후 순번", "OMITTED", null);
        // 접수 뒤 종료된 현재 대화 자체도 이전 세션 문맥에는 포함하지 않는다.
        end(conversationId);
        ready(conversationId, "현재 세션 요약");

        var metadata = context.read(accepted);

        assertThat(metadata.requestId()).isNotEqualTo(requestKey);
        assertThat(metadata.conversationId()).isEqualTo(conversationId);
        assertThat(metadata.turnId()).isEqualTo(accepted.turn().turnId());
        assertThat(metadata.locale()).isEqualTo("ko-KR");
        assertThat(OffsetDateTime.parse(metadata.deadline())).isEqualTo(accepted.processingDeadlineAt());
        assertThat(metadata.child()).isEqualTo(new AiTurnMetadata.Child("별이", List.of("축구")));
        assertThat(metadata.previousSummaries()).extracting(AiTurnMetadata.PreviousSummary::summary)
                .containsExactly("동률 높음", "동률 낮음", "세 번째");
        assertThat(metadata.previousTurns()).containsExactly(
                new AiTurnMetadata.PreviousTurn(1, "[아이 가공문]", "허용 답변"),
                new AiTurnMetadata.PreviousTurn(2, "실패 발화의 허용 원문", null),
                new AiTurnMetadata.PreviousTurn(4, null, "[답변 가공문]"));
        assertThat(metadata.personalizationDocument()).isEqualTo("허용 문서");
    }

    @Test
    void returnsEmptyContextAndDoesNotReuseAcceptanceFromReplayOrAmbientTransaction() {
        var child = child();
        var conversationId = conversation(child.id(), STARTED_AT);
        var requestKey = UUID.randomUUID();
        var accepted = accept(child, conversationId, requestKey);
        var replay = accept(child, conversationId, requestKey);

        assertThatThrownBy(() -> context.read(replay)).isInstanceOf(IllegalArgumentException.class);
        var transaction = new TransactionTemplate(transactions);
        assertThatThrownBy(() -> transaction.execute(_ -> context.read(accepted)))
                .isInstanceOf(IllegalTransactionStateException.class);
        var metadata = context.read(accepted);
        assertThat(metadata.child().interests()).isEmpty();
        assertThat(metadata.previousSummaries()).isEmpty();
        assertThat(metadata.previousTurns()).isEmpty();
        assertThat(metadata.personalizationDocument()).isNull();
        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
        assertThat(gateway.request(new AiTurnRequest(AUDIO, metadata)).getStatusCode().value()).isEqualTo(200);
    }

    @Test
    void reflectsChangesAfterAcceptanceAndKeepsOneSnapshotDuringConcurrentUpdates() throws Exception {
        var child = child();
        var prior = ended(child.id(), STARTED_AT.minusHours(1));
        ready(prior, "접수 이전");
        var conversationId = conversation(child.id(), STARTED_AT);
        history(conversationId, 1, "SUCCEEDED", "VISIBLE", "접수 이전 발화", "OMITTED", null);
        var accepted = accept(child, conversationId, UUID.randomUUID());
        var transaction = new TransactionTemplate(transactions);
        writeContext(transaction, child.id(), prior, conversationId, "스냅샷");
        var firstSelect = new CountDownLatch(1);
        var writerCommitted = new CountDownLatch(1);
        doAnswer(invocation -> {
            var profile = invocation.callRealMethod();
            assertThat(jdbc.queryForObject("SHOW transaction_isolation", String.class)).isEqualTo("repeatable read");
            assertThat(jdbc.queryForObject("SHOW transaction_read_only", String.class)).isEqualTo("on");
            firstSelect.countDown();
            assertThat(writerCommitted.await(10, TimeUnit.SECONDS)).isTrue();
            return profile;
        }).when(children).findOwned(child.accountId(), child.id());

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var reading = executor.submit(() -> {
                var metadata = context.read(accepted);
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                return metadata;
            });
            try {
                assertThat(firstSelect.await(10, TimeUnit.SECONDS)).isTrue();
                writeContext(transaction, child.id(), prior, conversationId, "동시 갱신");
            }
            finally {
                writerCommitted.countDown();
            }
            assertVersion(reading.get(10, TimeUnit.SECONDS), "스냅샷");
        }
        assertVersion(context.read(accepted), "동시 갱신");
    }

    @Test
    void propagatesReadFailureAndLeavesStateForTheCallerAfterClosingTheTransaction() {
        var child = child();
        var conversationId = conversation(child.id(), STARTED_AT);
        var accepted = accept(child, conversationId, UUID.randomUUID());
        doThrow(new DataAccessResourceFailureException("문맥 조회 테스트 실패"))
                .when(children).findPersonalizationDocument(child.id());

        assertThatThrownBy(() -> context.read(accepted)).isInstanceOf(DataAccessResourceFailureException.class);
        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
        assertThat(jdbc.queryForObject("SELECT status FROM conversation_turns WHERE id = ?", String.class,
                accepted.turn().turnId())).isEqualTo("PROCESSING");
    }

    private void assertVersion(AiTurnMetadata metadata, String value) {
        assertThat(metadata.child().nickname()).isEqualTo(value);
        assertThat(metadata.child().interests()).containsExactly(value);
        assertThat(metadata.previousSummaries()).extracting(AiTurnMetadata.PreviousSummary::summary).containsExactly(value);
        assertThat(metadata.previousTurns()).containsExactly(new AiTurnMetadata.PreviousTurn(1, value, null));
        assertThat(metadata.personalizationDocument()).isEqualTo(value);
    }

    private void writeContext(TransactionTemplate transaction, UUID childId, UUID previousId, UUID conversationId, String value) {
        transaction.executeWithoutResult(_ -> {
            jdbc.execute("SET LOCAL lock_timeout = '3s'");
            jdbc.update("UPDATE children SET nickname = ?, interests = ARRAY[?], personalization_document = ? WHERE id = ?",
                    value, value, value, childId);
            jdbc.update("UPDATE conversations SET summary = ? WHERE id = ?", value, previousId);
            jdbc.update("UPDATE conversation_turns SET child_text = ? WHERE conversation_id = ? AND sequence = 1",
                    value, conversationId);
        });
    }

    private ChildIds child() {
        var accountId = UUID.randomUUID();
        var childId = UUID.randomUUID();
        jdbc.update("INSERT INTO accounts (id, email) VALUES (?, ?)", accountId, accountId + "@example.invalid");
        jdbc.update("""
                INSERT INTO children (id, account_id, name, nickname, birth_date, gender, character_id)
                VALUES (?, ?, '가나다', '별이', DATE '2020-05-12', 'FEMALE', 'test-character')
                """, childId, accountId);
        return new ChildIds(accountId, childId);
    }

    private UUID conversation(UUID childId, OffsetDateTime startedAt) {
        return conversation(childId, UUID.randomUUID(), startedAt);
    }

    private UUID conversation(UUID childId, UUID id, OffsetDateTime startedAt) {
        jdbc.update("""
                INSERT INTO conversations (id, child_id, client_request_id, service_date, scheduled_end_at,
                    status, summary_status, started_at)
                VALUES (?, ?, ?, DATE '2026-10-03', '2026-10-04T00:00:00+09:00', 'ACTIVE', 'NOT_STARTED', ?)
                """, id, childId, UUID.randomUUID(), startedAt);
        return id;
    }

    private UUID ended(UUID childId, OffsetDateTime at) {
        return ended(childId, UUID.randomUUID(), at);
    }

    private UUID ended(UUID childId, UUID id, OffsetDateTime at) {
        conversation(childId, id, at);
        end(id);
        return id;
    }

    private void end(UUID id) {
        jdbc.update("""
                UPDATE conversations SET status = 'ENDED', summary_status = 'EMPTY',
                    end_requested_at = started_at, ended_at = started_at, end_reason = 'MANUAL'
                WHERE id = ?
                """, id);
    }

    private void ready(UUID id, String text) {
        jdbc.update("""
                UPDATE conversations SET summary_status = 'READY', title = '테스트 제목', topic = '테스트 주제', summary = ?,
                    summary_started_at = ended_at, summary_completed_at = ended_at,
                    summary_deadline_at = ended_at + interval '60 seconds'
                WHERE id = ?
                """, text, id);
    }

    private void history(UUID conversationId, int sequence, String status, String childVisibility, String childText,
                         String replyVisibility, String replyText) {
        jdbc.update("""
                INSERT INTO conversation_turns (id, conversation_id, client_request_id, request_hash, sequence, status,
                    child_text_visibility, child_text, reply_text_visibility, reply_text, error_code,
                    created_at, processing_deadline_at, completed_at)
                VALUES (?, ?, ?, repeat('0', 64), ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, UUID.randomUUID(), conversationId, UUID.randomUUID(), sequence, status, childVisibility, childText,
                replyVisibility, replyText, "FAILED".equals(status) ? "AI_UPSTREAM_FAILED" : null,
                ACCEPTED_AT.minusMinutes(1), ACCEPTED_AT.minusSeconds(40), ACCEPTED_AT.minusSeconds(59));
    }

    private TurnAcceptanceService.Acceptance accept(ChildIds child, UUID conversationId, UUID key) {
        var session = security.createLoginContext(child.accountId(), null);
        jdbc.update("INSERT INTO conversation_session_links (session_security_id, conversation_id, bound_at) VALUES (?, ?, ?)",
                session.securityContextId(), conversationId, STARTED_AT);
        return acceptance.accept(session, child.id(), conversationId, key, AUDIO);
    }

    private record ChildIds(UUID accountId, UUID id) { }
}
