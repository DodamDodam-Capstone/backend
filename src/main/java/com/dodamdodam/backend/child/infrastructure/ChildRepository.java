package com.dodamdodam.backend.child.infrastructure;

import com.dodamdodam.backend.child.dto.ChildPersonalizationDocument;
import com.dodamdodam.backend.child.dto.ChildView;
import com.dodamdodam.backend.child.dto.CreateChildRequest;
import com.dodamdodam.backend.child.exception.ChildException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Repository;

@Repository
public class ChildRepository {

    private static final String COLUMNS = "id, name, nickname, birth_date, gender, interests, character_id, created_at";
    private static final RowMapper<ChildView> CHILD_ROW = (result, row) -> {
        var interests = result.getArray("interests");
        try {
            return new ChildView(result.getObject("id", UUID.class), result.getString("name"),
                    result.getString("nickname"), result.getObject("birth_date", LocalDate.class),
                    ChildView.Gender.valueOf(result.getString("gender")), List.of((String[]) interests.getArray()),
                    result.getString("character_id"), result.getObject("created_at", OffsetDateTime.class)
                    .withOffsetSameInstant(ZoneOffset.ofHours(9)).truncatedTo(ChronoUnit.SECONDS));
        }
        finally {
            interests.free();
        }
    };

    private final JdbcTemplate jdbc;

    /** 기존 JDBC 연결과 예외 변환을 사용한다. */
    public ChildRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 정규화된 프로필을 저장하며 계정당 중복만 빈 결과로 반환한다. */
    public Optional<ChildView> insert(UUID accountId, CreateChildRequest normalized) {
        try {
            return jdbc.query("""
                    INSERT INTO children (id, account_id, name, nickname, birth_date, gender, interests, character_id)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT (account_id) DO NOTHING
                    RETURNING
                    """ + COLUMNS, CHILD_ROW, UUID.randomUUID(), accountId, normalized.name(), normalized.nickname(),
                    normalized.birthDate(), normalized.gender().name(),
                    new SqlArrayValue("text", normalized.interests().toArray()), normalized.characterId())
                    .stream().findFirst();
        }
        catch (DataAccessException failure) {
            throw new ChildException(failure);
        }
    }

    /** 로그인 계정에 등록된 자녀만 조회하며 미등록 계정은 빈 목록을 반환한다. */
    public List<ChildView> findByAccountId(UUID accountId) {
        try {
            return jdbc.query("SELECT " + COLUMNS + " FROM children WHERE account_id = ?", CHILD_ROW, accountId);
        }
        catch (DataAccessException failure) {
            throw new ChildException(failure);
        }
    }

    /** 계정과 자녀를 함께 조회해 미소유·미존재를 같은 빈 결과로 처리한다. */
    public Optional<ChildView> findOwned(UUID accountId, UUID childId) {
        try {
            return jdbc.query("SELECT " + COLUMNS + " FROM children WHERE id = ? AND account_id = ?",
                    CHILD_ROW, childId, accountId).stream().findFirst();
        }
        catch (DataAccessException failure) {
            throw new ChildException(failure);
        }
    }

    /** 현재 업무 트랜잭션에서 소유 자녀 행을 잠가 자녀별 변경을 직렬화한다. */
    public Optional<ChildView> findOwnedForUpdate(UUID accountId, UUID childId) {
        try {
            return jdbc.query("SELECT " + COLUMNS + " FROM children WHERE id = ? AND account_id = ? FOR UPDATE",
                    CHILD_ROW, childId, accountId).stream().findFirst();
        }
        catch (DataAccessException failure) {
            throw new ChildException(failure);
        }
    }

    /** 선행 소유권 검사를 마친 내부 문맥 조회에 사용할 프로필을 읽는다. */
    public Optional<ChildView> findById(UUID childId) {
        try {
            return jdbc.query("SELECT " + COLUMNS + " FROM children WHERE id = ?", CHILD_ROW, childId)
                    .stream().findFirst();
        }
        catch (DataAccessException failure) {
            throw new ChildException(failure);
        }
    }

    /** 선행 접근 검증을 마친 내부 호출용이며 빈 결과는 아이 미존재, 문서 null은 미생성이다. */
    public Optional<ChildPersonalizationDocument> findPersonalizationDocument(UUID childId) {
        try {
            return jdbc.query("SELECT personalization_document FROM children WHERE id = ?",
                    (result, row) -> new ChildPersonalizationDocument(result.getString("personalization_document")),
                    childId).stream().findFirst();
        }
        catch (DataAccessException failure) {
            throw new ChildException(failure);
        }
    }

    /**
     * 호출자가 저장 허용·형식·기한을 검증한 전체 문서를 교체하며 미존재나 기존 값 불일치는 false다.
     * 요약과 함께 저장할 때는 호출자의 트랜잭션과 상위 잠금 순서를 따른다.
     */
    public boolean replacePersonalizationDocument(UUID childId, String expectedDocument, String newDocument) {
        // null 응답은 삭제 지시가 아니므로 DB에 접근하기 전에 거부한다.
        Objects.requireNonNull(newDocument, "새 개인화 문서는 null일 수 없습니다.");
        try {
            // NULL을 포함한 비교와 교체를 한 문장으로 실행해 뒤늦은 응답의 덮어쓰기를 막는다.
            return jdbc.update("""
                    UPDATE children SET personalization_document = ?
                    WHERE id = ? AND personalization_document IS NOT DISTINCT FROM ?
                    """, newDocument, childId, expectedDocument) == 1;
        }
        catch (DataAccessException failure) {
            throw new ChildException(failure);
        }
    }
}
