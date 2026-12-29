package com.dodamdodam.backend.conversation.infrastructure;

import com.dodamdodam.backend.TestcontainersConfiguration;
import com.dodamdodam.backend.conversation.domain.ConversationServiceHours;
import com.dodamdodam.backend.conversation.domain.TextVisibility;
import com.dodamdodam.backend.conversation.domain.TurnStatus;
import com.dodamdodam.backend.conversation.dto.TurnView;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.transaction.annotation.Transactional;

import static org.assertj.core.api.Assertions.assertThat;

@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = "spring.session.jdbc.cleanup-cron=-")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Transactional
class ConversationResumeRepositoryTests {

    @Autowired private JdbcTemplate jdbc;
    @Autowired private ConversationRepository repository;
    @Autowired private ConversationTurnRepository turns;

    @Test
    void repeatKeepsOriginalBinding() {
        var account = UUID.randomUUID();
        var original = UUID.randomUUID();
        var newLogin = UUID.randomUUID();
        var startedAt = OffsetDateTime.parse("2026-10-03T09:00:00.123456+09:00");
        var firstResume = startedAt.plusMinutes(10);

        var conversation = createConversation(account, startedAt);
        jdbc.update("""
                INSERT INTO session_security (id, account_id, session_version)
                VALUES (?, ?, 0), (?, ?, 0)
                """, original, account, newLogin, account);
        repository.insertLink(original, conversation, startedAt);

        // 재로그인 후 새로고침해도 최초 연결 시각과 기존 세션을 보존한다.
        repository.ensureResumeLink(newLogin, conversation, firstResume);
        repository.ensureResumeLink(newLogin, conversation, startedAt.plusMinutes(20));

        // PostgreSQL의 시각 반환 오프셋과 무관하게 마이크로초까지 비교한다.
        record Binding(UUID contextId, Instant boundAt, Instant recoveryUntil) { }
        var links = jdbc.query("""
                SELECT session_security_id, bound_at, end_recovery_until
                FROM conversation_session_links WHERE conversation_id = ?
                """, (row, _) -> {
            var recovery = row.getObject("end_recovery_until", OffsetDateTime.class);
            return new Binding(row.getObject("session_security_id", UUID.class),
                    row.getObject("bound_at", OffsetDateTime.class).toInstant(),
                    recovery == null ? null : recovery.toInstant());
        }, conversation);

        assertThat(links).containsExactlyInAnyOrder(
                new Binding(original, startedAt.toInstant(), null),
                new Binding(newLogin, firstResume.toInstant(), null));
    }

    @Test
    void returnsAllAllowedTurnsInSequence() {
        var startedAt = OffsetDateTime.parse("2026-10-03T09:00:00+09:00");
        var conversation = createConversation(UUID.randomUUID(), startedAt);
        var other = createConversation(UUID.randomUUID(), startedAt);
        turns.insertProcessing(UUID.randomUUID(), other, UUID.randomUUID(), "b".repeat(64),
                1, startedAt, startedAt.plusSeconds(30));

        var expected = new ArrayList<TurnView>();
        for (int sequence = 1; sequence <= 99; sequence++) {
            var createdAt = startedAt.plusMinutes(sequence);
            expected.add(new TurnView(UUID.randomUUID(), sequence, TurnStatus.SUCCEEDED,
                    "질문 " + sequence, TextVisibility.VISIBLE, "가려진 답변", TextVisibility.REDACTED,
                    createdAt, createdAt.plusSeconds(1), null));
        }
        expected.add(new TurnView(UUID.randomUUID(), 100, TurnStatus.FAILED,
                "가려진 질문", TextVisibility.REDACTED, null, TextVisibility.OMITTED,
                startedAt.plusMinutes(100), startedAt.plusMinutes(100).plusSeconds(30), "AI_TIMEOUT"));
        expected.add(new TurnView(UUID.randomUUID(), 101, TurnStatus.PROCESSING,
                null, TextVisibility.OMITTED, null, TextVisibility.OMITTED,
                startedAt.plusMinutes(101), null, null));

        // 저장 순서와 무관하게 100건을 넘는 발화도 마지막 처리 중 발화까지 복원해야 한다.
        for (var turn : expected.reversed()) {
            insertTurn(conversation, turn);
        }

        List<TurnView> actual = turns.listResumeTurns(conversation);

        assertThat(actual).usingRecursiveComparison()
                .withComparatorForType(OffsetDateTime.timeLineOrder(), OffsetDateTime.class)
                .isEqualTo(expected);
    }

    private UUID createConversation(UUID account, OffsetDateTime startedAt) {
        var child = UUID.randomUUID();
        var conversation = UUID.randomUUID();
        jdbc.update("INSERT INTO accounts (id, email) VALUES (?, ?)", account, account + "@example.invalid");
        jdbc.update("""
                INSERT INTO children (id, account_id, name, nickname, birth_date, gender, character_id)
                VALUES (?, ?, '가나', '별이', DATE '2020-05-12', 'FEMALE', 'test-character')
                """, child, account);
        repository.insertActive(conversation, child, UUID.randomUUID(), startedAt,
                ConversationServiceHours.requireOpen(startedAt)).orElseThrow();
        return conversation;
    }

    private void insertTurn(UUID conversation, TurnView turn) {
        jdbc.update("""
                INSERT INTO conversation_turns (id, conversation_id, client_request_id, request_hash,
                    sequence, status, child_text, child_text_visibility, reply_text, reply_text_visibility,
                    created_at, processing_deadline_at, completed_at, error_code)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, turn.turnId(), conversation, UUID.randomUUID(), "a".repeat(64),
                turn.sequence(), turn.status().name(), turn.childText(), turn.childTextVisibility().name(),
                turn.replyText(), turn.replyTextVisibility().name(), turn.createdAt(),
                turn.createdAt().plusSeconds(30), turn.completedAt(), turn.errorCode());
    }
}
