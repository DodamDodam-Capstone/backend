package com.dodamdodam.backend.conversation.infrastructure;

import com.dodamdodam.backend.TestcontainersConfiguration;
import com.dodamdodam.backend.conversation.domain.ConversationServiceHours;
import java.time.OffsetDateTime;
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
class ConversationEndRepositoryTests {

    @Autowired private JdbcTemplate jdbc;
    @Autowired private ConversationRepository conversations;
    @Autowired private ConversationClosureRepository repository;

    @Test
    void readsOnlyTheRequestedContextAndConversation() {
        var account = UUID.randomUUID();
        var contextA = UUID.randomUUID();
        var contextB = UUID.randomUUID();
        var unlinked = UUID.randomUUID();
        var boundAt = OffsetDateTime.parse("2026-10-03T09:00:00.123456+09:00");
        var conversationId = createConversation(account, boundAt);
        var otherConversation = createConversation(UUID.randomUUID(), boundAt);
        jdbc.update("""
                INSERT INTO session_security (id, account_id, session_version)
                VALUES (?, ?, 0), (?, ?, 0), (?, ?, 0)
                """, contextA, account, contextB, account, unlinked, account);
        conversations.insertLink(contextA, conversationId, boundAt);
        conversations.insertLink(contextB, conversationId, boundAt.plusMinutes(1));

        // 같은 대화의 두 로그인 중 B에만 복구 기한을 지정해 다른 문맥의 값이 섞이는지 확인한다.
        var endedAt = OffsetDateTime.parse("2026-10-03T09:05:00.654321+09:00");
        repository.beginClosing(conversationId, endedAt.minusSeconds(1), "MANUAL");
        repository.finishClosing(conversationId, endedAt, null);
        var recoveryUntil = endedAt.plusSeconds(600);
        assertThat(jdbc.update("""
                UPDATE conversation_session_links SET end_recovery_until = ?
                WHERE session_security_id = ? AND conversation_id = ?
                """, recoveryUntil, contextB, conversationId)).isOne();

        var first = repository.findEndLinkForUpdate(contextA, conversationId).orElseThrow();
        assertThat(first.boundAt().toInstant()).isEqualTo(boundAt.toInstant());
        assertThat(first.endRecoveryUntil()).isNull();

        var second = repository.findEndLinkForUpdate(contextB, conversationId).orElseThrow();
        assertThat(second.boundAt().toInstant()).isEqualTo(boundAt.plusMinutes(1).toInstant());
        assertThat(second.endRecoveryUntil().toInstant()).isEqualTo(recoveryUntil.toInstant());

        assertThat(repository.findEndLinkForUpdate(contextA, otherConversation)).isEmpty();
        assertThat(repository.findEndLinkForUpdate(unlinked, conversationId)).isEmpty();
    }

    @Test
    void checksOnlyTheRequestedPairWithoutChangingLinks() {
        var account = UUID.randomUUID();
        var linked = UUID.randomUUID();
        var unlinked = UUID.randomUUID();
        var boundAt = OffsetDateTime.parse("2026-10-03T09:00:00.123456+09:00");
        var conversationId = createConversation(account, boundAt);
        var otherConversation = createConversation(UUID.randomUUID(), boundAt);
        jdbc.update("""
                INSERT INTO session_security (id, account_id, session_version)
                VALUES (?, ?, 0), (?, ?, 0)
                """, linked, account, unlinked, account);
        conversations.insertLink(linked, conversationId, boundAt);

        // 종료 전에는 복구 기한이 없어도 연결이 존재한다. 미연결 조회로 새 행을 만들면 안 된다.
        var links = """
                SELECT session_security_id, conversation_id, bound_at, end_recovery_until
                FROM conversation_session_links WHERE conversation_id IN (?, ?)
                """;
        var before = jdbc.queryForList(links, conversationId, otherConversation);
        assertThat(before).hasSize(1);

        assertThat(repository.hasEndLink(linked, conversationId)).isTrue();
        assertThat(repository.hasEndLink(unlinked, conversationId)).isFalse();
        assertThat(repository.hasEndLink(linked, otherConversation)).isFalse();

        assertThat(jdbc.queryForList(links, conversationId, otherConversation)).isEqualTo(before);
    }

    private UUID createConversation(UUID account, OffsetDateTime startedAt) {
        var child = UUID.randomUUID();
        var conversation = UUID.randomUUID();
        jdbc.update("INSERT INTO accounts (id, email) VALUES (?, ?)", account, account + "@example.invalid");
        jdbc.update("""
                INSERT INTO children (id, account_id, name, nickname, birth_date, gender, character_id)
                VALUES (?, ?, '가나', '별이', DATE '2020-05-12', 'FEMALE', 'test-character')
                """, child, account);
        conversations.insertActive(conversation, child, UUID.randomUUID(), startedAt,
                ConversationServiceHours.requireOpen(startedAt)).orElseThrow();
        return conversation;
    }
}
