package com.dodamdodam.backend.conversation.infrastructure;

import com.dodamdodam.backend.conversation.domain.ConversationServiceHours.ServiceWindow;
import com.dodamdodam.backend.conversation.dto.AiTurnMetadata.PreviousSummary;
import com.dodamdodam.backend.conversation.dto.StartConversationResult;
import com.dodamdodam.backend.conversation.exception.ConversationException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class ConversationRepository {

    private static final String COLUMNS = "id, status, started_at, service_date, scheduled_end_at";
    private static final RowMapper<StoredConversation> STORED_ROW = (row, _) -> new StoredConversation(
            row.getObject("id", UUID.class), row.getString("status"), row.getObject("started_at", OffsetDateTime.class),
            row.getObject("service_date", LocalDate.class), row.getObject("scheduled_end_at", OffsetDateTime.class));

    private final JdbcTemplate jdbc;

    /** 기존 업무 DB 연결과 트랜잭션에 참여하는 JDBC 저장소다. */
    public ConversationRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 트랜잭션 시작 시각이 아닌 호출 시점의 DB 시각을 읽는다. */
    public OffsetDateTime currentTime() {
        try {
            return jdbc.queryForObject("SELECT clock_timestamp()", (row, _) -> row.getObject(1, OffsetDateTime.class));
        }
        catch (DataAccessException failure) {
            throw new ConversationException(failure);
        }
    }

    /** 문맥 스냅샷에서 같은 아이의 이전 READY 요약을 대화 시작 최신순으로 최대 세 개 읽는다. */
    @Transactional(propagation = Propagation.MANDATORY)
    public List<PreviousSummary> listPreviousReadySummaries(UUID childId, UUID conversationId) {
        // READY에 저장된 허용 주제와 요약만 전송 대상으로 삼는다.
        try {
            return jdbc.query("""
                    SELECT previous.topic, previous.summary
                    FROM conversations current_session
                    JOIN conversations previous ON previous.child_id = current_session.child_id
                        AND previous.started_at <= current_session.started_at AND previous.id <> current_session.id
                    WHERE current_session.id = ? AND current_session.child_id = ?
                        AND previous.status = 'ENDED' AND previous.summary_status = 'READY'
                        AND btrim(previous.topic) <> '' AND btrim(previous.summary) <> ''
                    ORDER BY previous.started_at DESC, previous.id DESC
                    LIMIT 3
                    """, (row, _) -> new PreviousSummary(row.getString("topic"), row.getString("summary")),
                    conversationId, childId);
        }
        catch (DataAccessException failure) {
            throw new ConversationException(failure);
        }
    }

    /** 자녀 잠금 뒤 시작 키에 해당하는 대화 상태를 잠가 확인한다. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<StoredConversation> findRequestForUpdate(UUID childId, UUID clientRequestId) {
        try {
            return jdbc.query("SELECT " + COLUMNS + " FROM conversations WHERE child_id = ? AND client_request_id = ? FOR UPDATE",
                    STORED_ROW,
                    childId, clientRequestId).stream().findFirst();
        }
        catch (DataAccessException failure) {
            throw new ConversationException(failure);
        }
    }

    /** 소유 자녀 잠금 뒤 대상 대화를 잠그며 다른 자녀의 대화와 미존재를 구분하지 않는다. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<StoredConversation> findForUpdate(UUID childId, UUID conversationId) {
        try {
            return jdbc.query("SELECT " + COLUMNS + " FROM conversations WHERE child_id = ? AND id = ? FOR UPDATE",
                    STORED_ROW, childId, conversationId).stream().findFirst();
        }
        catch (DataAccessException failure) {
            throw new ConversationException(failure);
        }
    }

    /** 같은 자녀의 미종료 행을 잠그며, 종료 조정기와의 상태 변경도 직렬화한다. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<StoredConversation> findUnendedForUpdate(UUID childId) {
        try {
            return jdbc.query("SELECT " + COLUMNS + " FROM conversations WHERE child_id = ? AND status IN ('ACTIVE','CLOSING') FOR UPDATE",
                    STORED_ROW,
                    childId).stream().findFirst();
        }
        catch (DataAccessException failure) {
            throw new ConversationException(failure);
        }
    }

    /** 대화 잠금 뒤 현재 보안 문맥의 기존 연결만 잠가 확인하며 새 연결은 만들지 않는다. */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean hasLinkForUpdate(UUID securityContextId, UUID conversationId) {
        try {
            return !jdbc.queryForList("""
                    SELECT session_security_id FROM conversation_session_links
                    WHERE session_security_id = ? AND conversation_id = ? FOR UPDATE
                    """, UUID.class, securityContextId, conversationId).isEmpty();
        }
        catch (DataAccessException failure) {
            throw new ConversationException(failure);
        }
    }

    /** 미종료 부분 UNIQUE 충돌만 빈 결과로 구분하고, 다른 제약·저장 장애는 500 원인을 보존한다. */
    public Optional<StartConversationResult> insertActive(UUID id, UUID childId, UUID clientRequestId,
                                                         OffsetDateTime startedAt, ServiceWindow window) {
        try {
            return jdbc.query("""
                    INSERT INTO conversations (id, child_id, client_request_id, service_date, scheduled_end_at,
                        status, summary_status, started_at)
                    VALUES (?, ?, ?, ?, ?, 'ACTIVE', 'NOT_STARTED', ?)
                    ON CONFLICT (child_id) WHERE status IN ('ACTIVE','CLOSING') DO NOTHING
                    RETURNING id, status, started_at, service_date, scheduled_end_at
                    """, (row, _) -> new StartConversationResult(row.getObject("id", UUID.class), row.getString("status"),
                    row.getObject("started_at", OffsetDateTime.class), row.getObject("service_date", LocalDate.class),
                    row.getObject("scheduled_end_at", OffsetDateTime.class)),
                    id, childId, clientRequestId, window.serviceDate(), window.scheduledEndAt(), startedAt)
                    .stream().findFirst();
        }
        catch (DataAccessException failure) {
            throw new ConversationException(failure);
        }
    }

    /** 생성과 같은 트랜잭션에서 현재 보안 문맥의 최초 연결 시각을 저장한다. */
    public void insertLink(UUID securityContextId, UUID conversationId, OffsetDateTime boundAt) {
        try {
            jdbc.update("""
                    INSERT INTO conversation_session_links (session_security_id, conversation_id, bound_at)
                    VALUES (?, ?, ?)
                    """, securityContextId, conversationId, boundAt);
        }
        catch (DataAccessException failure) {
            throw new ConversationException(failure);
        }
    }

    /** 이어하기 시 현재 로그인 문맥을 연결하고 기존 연결의 최초 시각은 보존한다. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void ensureResumeLink(UUID securityContextId, UUID conversationId,
                                 OffsetDateTime boundAt) {
        try {
            jdbc.update("""
                INSERT INTO conversation_session_links (
                    session_security_id, conversation_id, bound_at
                )
                VALUES (?, ?, ?)
                ON CONFLICT (session_security_id, conversation_id) DO NOTHING
                """, securityContextId, conversationId, boundAt);
        }
        catch (DataAccessException failure) {
            throw new ConversationException(failure);
        }
    }

    /** 상태 판정 전용 내부 행이며 그대로 API에 노출하지 않는다. */
    public record StoredConversation(UUID conversationId, String status, OffsetDateTime startedAt,
                                      LocalDate serviceDate, OffsetDateTime scheduledEndAt) {

        /** 새 시각이나 ID를 만들지 않고 저장된 ACTIVE 시작 정보만 공개한다. */
        public StartConversationResult startResult() {
            return new StartConversationResult(conversationId, status, startedAt, serviceDate, scheduledEndAt);
        }
    }
}
