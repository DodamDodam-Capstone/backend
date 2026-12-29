package com.dodamdodam.backend.child.infrastructure;

import com.dodamdodam.backend.TestcontainersConfiguration;
import com.dodamdodam.backend.child.api.ChildExceptionHandler;
import com.dodamdodam.backend.child.dto.ChildView;
import com.dodamdodam.backend.child.dto.CreateChildRequest;
import com.dodamdodam.backend.child.exception.ChildException;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Import(TestcontainersConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"spring.session.jdbc.cleanup-cron=-"})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Transactional
class ChildRepositoryTests {

    @Autowired private JdbcTemplate jdbc;
    @Autowired private ChildRepository repository;
    @Autowired private JsonMapper jsonMapper;
    @Autowired private DataSource dataSource;
    @Autowired private PlatformTransactionManager transactions;

    private static final String DOCUMENT = "[synthetic-personalization] 별 관찰 놀이를 좋아한다.";

    /** 미생성 상태와 아이 미존재는 서로 다른 내부 조회 결과다. */
    @Test
    void distinguishesMissingChildFromNullDocument() {
        var childId = storedChild(account());
        var found = repository.findPersonalizationDocument(childId);

        assertThat(found).isPresent();
        assertThat(found.orElseThrow().personalizationDocument()).isNull();
        assertThat(repository.findPersonalizationDocument(UUID.randomUUID())).isEmpty();
        assertThat(repository.replacePersonalizationDocument(UUID.randomUUID(), null, DOCUMENT)).isFalse();
    }

    /** 최신 전체 문자열을 읽고 NULL·기존 값 일치에서만 해당 아이의 문서를 교체한다. */
    @Test
    void replacesOnlyMatchingDocumentAndKeepsOtherChildrenUnchanged() {
        var childId = repository.insert(account(), profile(List.of("그림"))).orElseThrow().childId();
        var other = storedChild(account());
        assertThat(repository.findPersonalizationDocument(childId).orElseThrow().personalizationDocument()).isNull();
        assertThat(repository.replacePersonalizationDocument(other, null, "[synthetic] other")).isTrue();
        assertThat(repository.replacePersonalizationDocument(childId, null, DOCUMENT)).isTrue();
        assertThat(repository.findPersonalizationDocument(childId).orElseThrow().personalizationDocument()).isEqualTo(DOCUMENT);
        var updated = DOCUMENT + "\n새 문서: 따옴표 '와 역슬래시 \\";
        assertThat(repository.replacePersonalizationDocument(childId, DOCUMENT, updated)).isTrue();
        assertThat(repository.replacePersonalizationDocument(childId, DOCUMENT, "[synthetic] stale")).isFalse();
        assertThat(repository.replacePersonalizationDocument(childId, null, "[synthetic] stale null")).isFalse();
        assertThat(repository.findPersonalizationDocument(childId).orElseThrow().personalizationDocument()).isEqualTo(updated);
        assertThat(repository.findPersonalizationDocument(other).orElseThrow().personalizationDocument()).isEqualTo("[synthetic] other");
    }

    /** 새 문서 NULL은 삭제 기능으로 해석하지 않는다. */
    @Test
    void rejectsNullReplacementWithoutDeletingDocument() {
        var childId = storedChild(account());
        repository.replacePersonalizationDocument(childId, null, DOCUMENT);
        assertThatThrownBy(() -> repository.replacePersonalizationDocument(childId, DOCUMENT, null))
                .isInstanceOf(NullPointerException.class).hasMessageNotContaining(DOCUMENT);
        assertThat(repository.findPersonalizationDocument(childId).orElseThrow().personalizationDocument()).isEqualTo(DOCUMENT);
    }

    /** DB 장애는 기존 업무 예외로 변환하며 공개 오류에 원인을 포함하지 않는다. */
    @ParameterizedTest
    @ValueSource(strings = {"READ", "REPLACE"})
    @ExtendWith(OutputCaptureExtension.class)
    void documentStorageErrorsDoNotExposeOriginal(String operation, CapturedOutput output) {
        var childId = storedChild(account());
        repository.replacePersonalizationDocument(childId, null, DOCUMENT);
        jdbc.execute("ALTER TABLE children RENAME TO unavailable_document_children");
        assertThatThrownBy(() -> {
            if (operation.equals("READ")) {
                repository.findPersonalizationDocument(childId);
            }
            else {
                repository.replacePersonalizationDocument(childId, DOCUMENT, DOCUMENT + " updated");
            }
        }).isInstanceOfSatisfying(ChildException.class, failure -> {
            assertThat(failure.code()).isEqualTo("INTERNAL_ERROR");
            assertThat(failure.getCause()).isInstanceOf(org.springframework.dao.DataAccessException.class);
            var response = new ChildExceptionHandler().handle(failure, new MockHttpServletResponse());
            assertThat(response.getStatusCode().value()).isEqualTo(500);
            assertThat(jsonMapper.writeValueAsString(response.getBody())).doesNotContain(DOCUMENT, "SELECT", "UPDATE");
        });
        assertThat(output.getAll()).doesNotContain(DOCUMENT);
    }

    /** 문서가 저장돼 있어도 기존 공개 프로필·내부 진단·JSON에는 본문을 내보내지 않는다. */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void hidesDocumentFromPublicProfileDiagnosticAndError(CapturedOutput output) {
        var childId = storedChild(account());
        repository.replacePersonalizationDocument(childId, null, DOCUMENT);
        var document = repository.findPersonalizationDocument(childId).orElseThrow();
        assertThat(document.personalizationDocument()).isEqualTo(DOCUMENT);
        assertThat(document.toString()).doesNotContain(DOCUMENT);
        assertThat(jsonMapper.writeValueAsString(document)).doesNotContain(DOCUMENT, "personalizationDocument");
        var profileJson = jsonMapper.writeValueAsString(repository.findById(childId).orElseThrow());
        assertThat(profileJson).doesNotContain(DOCUMENT, "personalizationDocument", "personalization_document");
        // 하위 예외가 원문을 포함해도 HTTP 응답에는 고정 메시지만 사용한다.
        var failure = new ChildException(new IllegalStateException(DOCUMENT));
        var response = new ChildExceptionHandler().handle(failure, new MockHttpServletResponse());
        assertThat(jsonMapper.writeValueAsString(response.getBody())).doesNotContain(DOCUMENT);
        assertThat(output.getAll()).doesNotContain(DOCUMENT);
    }

    /** 두 독립 트랜잭션이 같은 스냅샷을 읽은 뒤 경쟁해 한 결과만 남기는지 실제 DB에서 확인한다. */
    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"[synthetic] original"})
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void concurrentReplacementsChooseExactlyOneWinner(String original) throws Exception {
        var accountId = account();
        var childId = storedChild(accountId);
        if (original != null) {
            repository.replacePersonalizationDocument(childId, null, original);
        }
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var first = workers.submit(() -> competingReplacement(childId, original, "[synthetic] first", ready, start));
            var second = workers.submit(() -> competingReplacement(childId, original, "[synthetic] second", ready, start));
            try {
                assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            }
            finally {
                start.countDown();
            }
            var a = first.get(15, TimeUnit.SECONDS);
            var b = second.get(15, TimeUnit.SECONDS);
            assertThat(a.backendId()).isNotEqualTo(b.backendId());
            assertThat(a.changed() ^ b.changed()).isTrue();
            assertThat(repository.findPersonalizationDocument(childId).orElseThrow().personalizationDocument())
                    .isEqualTo(a.changed() ? "[synthetic] first" : "[synthetic] second");
        }
        finally {
            jdbc.update("DELETE FROM children WHERE id = ?", childId);
            jdbc.update("DELETE FROM accounts WHERE id = ?", accountId);
        }
    }

    /** V9 데이터가 존재하는 격리 스키마에 V10을 적용하여 이력·타입·초기값·프로필·제약을 확인한다. */
    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void migrationUpgradesExistingChildrenAndPreservesProfileAndConstraints() throws SQLException {
        var schema = "child_document_" + UUID.randomUUID().toString().replace("-", "");
        jdbc.execute("CREATE SCHEMA " + schema);
        try (var connection = dataSource.getConnection()) {
            var previousSchema = connection.getSchema();
            try {
                connection.setSchema(schema);
                var isolated = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
                Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema).target("9").load().migrate();
                var accountId = UUID.randomUUID();
                var childId = UUID.randomUUID();
                isolated.update("INSERT INTO accounts (id, email) VALUES (?, ?)", accountId, accountId + "@example.invalid");
                isolated.update("""
                        INSERT INTO children (id, account_id, name, nickname, birth_date, gender, interests, character_id)
                        VALUES (?, ?, '가나', '별이', '2020-05-12', 'FEMALE', ARRAY['그림','공룡'], 'test-character')
                        """, childId, accountId);
                var before = isolated.queryForMap("SELECT * FROM children WHERE id = ?", childId);
                // JDBC Array 객체의 연결·동등성에 의존하지 않고 PostgreSQL의 값으로 비교한다.
                before.remove("interests");
                var constraints = isolated.queryForList("""
                        SELECT conname, pg_get_constraintdef(oid) AS definition FROM pg_constraint
                        WHERE conrelid = 'children'::regclass ORDER BY conname
                        """);
                // 후속 migration 추가와 무관하게 V9 → V10 구간만 검증한다.
                var flyway = Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema).target("10").load();
                assertThat(flyway.migrate().migrationsExecuted).isEqualTo(1);
                flyway.validate();
                assertThat(flyway.info().current().getVersion().toString()).isEqualTo("10");
                assertThat(flyway.migrate().migrationsExecuted).isZero();
                assertThat(isolated.queryForMap("""
                        SELECT data_type, is_nullable, column_default FROM information_schema.columns
                        WHERE table_schema = ? AND table_name = 'children' AND column_name = 'personalization_document'
                        """, schema)).containsEntry("data_type", "text").containsEntry("is_nullable", "YES")
                        .containsEntry("column_default", null);
                var after = isolated.queryForMap("SELECT * FROM children WHERE id = ?", childId);
                assertThat(after.remove("personalization_document")).isNull();
                after.remove("interests");
                assertThat(after).isEqualTo(before);
                assertThat(isolated.queryForObject("SELECT interests = ARRAY['그림','공룡'] FROM children WHERE id = ?",
                        Boolean.class, childId)).isTrue();
                assertThat(isolated.queryForList("""
                        SELECT conname, pg_get_constraintdef(oid) AS definition FROM pg_constraint
                        WHERE conrelid = 'children'::regclass ORDER BY conname
                        """)).isEqualTo(constraints);
                var isolatedRepository = new ChildRepository(isolated);
                assertThat(isolatedRepository.insert(accountId, profile(List.of()))).isEmpty();
                assertThatThrownBy(() -> isolated.update("UPDATE children SET nickname = '' WHERE id = ?", childId))
                        .isInstanceOf(DataIntegrityViolationException.class);
                assertThatThrownBy(() -> isolated.update("DELETE FROM accounts WHERE id = ?", accountId))
                        .isInstanceOf(DataIntegrityViolationException.class);
                var newAccount = UUID.randomUUID();
                isolated.update("INSERT INTO accounts (id, email) VALUES (?, ?)", newAccount, newAccount + "@example.invalid");
                var newChild = isolatedRepository.insert(newAccount, profile(List.of())).orElseThrow();
                assertThat(isolatedRepository.findPersonalizationDocument(newChild.childId()).orElseThrow().personalizationDocument()).isNull();
            }
            finally {
                connection.setSchema(previousSchema);
            }
        }
        finally {
            jdbc.execute("DROP SCHEMA " + schema + " CASCADE");
        }
    }

    /** 같은 기존 문서를 읽은 두 트랜잭션을 배리어에서 만나게 하고 각각 조건부 교체한다. */
    private Replacement competingReplacement(UUID childId, String original, String updated,
                                               CountDownLatch ready, CountDownLatch start) {
        return new TransactionTemplate(transactions).execute(status -> {
            var backend = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
            assertThat(repository.findPersonalizationDocument(childId).orElseThrow().personalizationDocument()).isEqualTo(original);
            ready.countDown();
            try {
                assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
            }
            catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("개인화 문서 경쟁 테스트 중단", interrupted);
            }
            return new Replacement(backend, repository.replacePersonalizationDocument(childId, original, updated));
        });
    }

    private record Replacement(int backendId, boolean changed) { }

    @Test
    void storesSeparateNameAndNickname() {
        var accountId = account();

        var child = repository.insert(accountId, profile(List.of())).orElseThrow();

        assertThat(child.name()).isEqualTo("가나");
        assertThat(child.nickname()).isEqualTo("별이");
        assertThat(child.birthDate()).isEqualTo(LocalDate.of(2020, 5, 12));
        assertThat(child.gender()).isEqualTo(ChildView.Gender.FEMALE);
        assertThat(child.characterId()).isEqualTo("test-character");
        assertThat(jdbc.queryForObject("SELECT account_id FROM children WHERE id = ?", UUID.class, child.childId()))
                .isEqualTo(accountId);
    }

    @Test
    void rejectsSecondChildForSameAccount() {
        var accountId = account();
        var first = repository.insert(accountId, profile(List.of())).orElseThrow();
        var otherProfile = new CreateChildRequest("다라", "달이", LocalDate.of(2021, 6, 13),
                ChildView.Gender.MALE, List.of("우주"), "other-character");

        assertThat(repository.insert(accountId, otherProfile)).isEmpty();
        assertThat(repository.findById(first.childId())).contains(first);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM children WHERE account_id = ?", Integer.class, accountId))
                .isEqualTo(1);
    }

    @Test
    void permitsSameProfileAcrossAccounts() {
        var first = repository.insert(account(), profile(List.of())).orElseThrow();
        var second = repository.insert(account(), profile(List.of())).orElseThrow();

        assertThat(first.childId()).isNotEqualTo(second.childId());
        assertThat(second.name()).isEqualTo("가나");
        assertThat(second.nickname()).isEqualTo("별이");
    }

    @Test
    void keepsInterestOrderAndEmptyArray() {
        var ordered = repository.insert(account(), profile(List.of("그림", "공룡"))).orElseThrow();
        var empty = repository.insert(account(), profile(List.of())).orElseThrow();

        assertThat(ordered.interests()).containsExactly("그림", "공룡");
        assertThat(repository.findById(ordered.childId()).orElseThrow().interests()).containsExactly("그림", "공룡");
        assertThat(empty.interests()).isEmpty();
        assertThat(repository.findById(empty.childId()).orElseThrow().interests()).isEmpty();
    }

    @Test
    void preservesArrayEscapesWithoutSqlInterpolation() {
        var child = repository.insert(account(), profile(List.of("별,달", "\"따옴표\"", "역\\슬래시", "😀")))
                .orElseThrow();

        assertThat(repository.findById(child.childId()).orElseThrow().interests())
                .containsExactly("별,달", "\"따옴표\"", "역\\슬래시", "😀");
    }

    @Test
    void rejectsMissingAccount() {
        assertThatThrownBy(() -> repository.insert(UUID.randomUUID(), profile(List.of())))
                .isInstanceOfSatisfying(ChildException.class, failure -> {
                    assertThat(failure.code()).isEqualTo("INTERNAL_ERROR");
                    assertThat(failure.fields()).isEmpty();
                    assertThat(failure.getCause()).isInstanceOf(DataIntegrityViolationException.class);
                    assertThat(failure.getMessage()).doesNotContain("INSERT", "test-character");
                });
    }

    @Test
    void otherConstraintFailuresAreNotChildLimitConflicts() {
        var invalid = new CreateChildRequest("가나다라마바", "별이", LocalDate.of(2020, 5, 12),
                ChildView.Gender.FEMALE, List.of(), "test-character");

        assertThatThrownBy(() -> repository.insert(account(), invalid))
                .isInstanceOf(ChildException.class).hasCauseInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void findByAccountIdReturnsOnlyOwnedProfiles() {
        var owner = account();
        var other = account();
        var otherChild = repository.insert(other, profile(List.of())).orElseThrow();

        assertThat(repository.findByAccountId(owner)).isEmpty();

        var child = repository.insert(owner, profile(List.of("그림", "공룡"))).orElseThrow();
        assertThat(repository.findByAccountId(owner)).containsExactly(child);
        assertThat(repository.findByAccountId(other)).containsExactly(otherChild);
    }

    @Test
    void findsOnlyTheRequestedChildAndOwner() {
        var owner = account();
        var other = account();
        var child = repository.insert(owner, profile(List.of())).orElseThrow();

        assertThat(repository.findOwned(owner, child.childId())).contains(child);
        assertThat(repository.findOwned(other, child.childId())).isEmpty();
        assertThat(repository.findOwned(owner, UUID.randomUUID())).isEmpty();
        assertThat(repository.findById(child.childId())).contains(child);
        assertThat(repository.findById(UUID.randomUUID())).isEmpty();
    }

    @Test
    void createdAtUsesKstSecondsWithoutChangingStoredTimestamp() throws Exception {
        var childId = storedChild(account());
        jdbc.update("UPDATE children SET created_at = TIMESTAMPTZ '2026-09-30 05:00:00.123456+00' WHERE id = ?", childId);

        var child = repository.findById(childId).orElseThrow();
        var json = jsonMapper.readTree(jsonMapper.writeValueAsString(child));

        assertThat(child.createdAt()).isEqualTo(OffsetDateTime.parse("2026-09-30T14:00:00+09:00"));
        assertThat(child.createdAt().getOffset()).isEqualTo(ZoneOffset.ofHours(9));
        assertThat(json.get("createdAt").stringValue()).isEqualTo("2026-09-30T14:00:00+09:00");
        assertThat(json.get("nickname").stringValue()).isEqualTo("별이");
        assertThat(json.get("birthDate").stringValue()).isEqualTo("2020-05-12");
        assertThat(json.size()).isEqualTo(8);
        assertThat(json.has("accountId")).isFalse();
        var stored = jdbc.queryForObject("SELECT created_at FROM children WHERE id = ?",
                (result, row) -> result.getObject(1, OffsetDateTime.class), childId);
        assertThat(stored.toInstant()).isEqualTo(OffsetDateTime.parse("2026-09-30T05:00:00.123456Z").toInstant());
    }

    @ParameterizedTest
    @ValueSource(strings = {"ID", "OWNER", "ACCOUNT"})
    void lookupFailureRetainsItsStorageCause(String lookup) {
        jdbc.execute("ALTER TABLE children RENAME TO unavailable_children");

        assertThatThrownBy(() -> {
            switch (lookup) {
                case "ID" -> repository.findById(UUID.randomUUID());
                case "OWNER" -> repository.findOwned(UUID.randomUUID(), UUID.randomUUID());
                case "ACCOUNT" -> repository.findByAccountId(UUID.randomUUID());
                default -> throw new AssertionError(lookup);
            }
        }).isInstanceOfSatisfying(ChildException.class, failure -> {
            assertThat(failure.code()).isEqualTo("INTERNAL_ERROR");
            assertThat(failure.getCause()).isInstanceOf(org.springframework.dao.DataAccessException.class);
        });
    }

    @Test
    void migrationCreatesChildrenWithOwnershipConstraints() {
        assertThat(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM information_schema.tables
                               WHERE table_schema = 'public' AND table_name = 'children')
                """, Boolean.class)).isTrue();

        var accountId = account();
        var childId = storedChild(accountId);
        assertThat(jdbc.queryForObject("SELECT account_id FROM children WHERE id = ?", UUID.class, childId))
                .isEqualTo(accountId);
        assertThat(jdbc.queryForObject("SELECT cardinality(interests) FROM children WHERE id = ?", Integer.class, childId))
                .isZero();
    }

    @Test
    void databaseRejectsSecondChildForSameAccount() {
        var accountId = account();
        storedChild(accountId);

        assertThatThrownBy(() -> storedChild(accountId)).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void databaseRejectsMissingAccount() {
        assertThatThrownBy(() -> storedChild(UUID.randomUUID())).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void childOwnershipPreventsAccountDeletion() {
        var accountId = account();
        storedChild(accountId);

        assertThatThrownBy(() -> jdbc.update("DELETE FROM accounts WHERE id = ?", accountId))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "name = NULL", "name = ''", "name = ' 가나다'", "name = '가나다 '", "name = '가나다라마바'",
            "nickname = NULL", "nickname = ''", "nickname = ' 별이'", "nickname = '별이 '",
            "nickname = repeat('가', 21)", "birth_date = NULL", "birth_date = 'infinity'::date",
            "gender = NULL", "gender = 'UNSPECIFIED'", "gender = 'FEMALE' || chr(10)",
            "character_id = NULL", "character_id = ''", "character_id = repeat('a', 65)",
            "character_id = '캐릭터'", "character_id = 'test-character' || chr(10)",
            "interests = NULL", "interests = ARRAY[NULL]::text[]",
            "interests = array_fill('놀이'::text, ARRAY[11])",
            "interests = ARRAY[['공룡','그림'],['우주','과학']]",
            "created_at = NULL", "created_at = '-infinity'::timestamptz"
    })
    void databaseRejectsInvalidStoredProfile(String assignment) {
        var childId = storedChild(account());

        assertThatThrownBy(() -> jdbc.update("UPDATE children SET " + assignment + " WHERE id = ?", childId))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void databaseLengthsCountUnicodeCodePoints() {
        var childId = storedChild(account());

        jdbc.update("UPDATE children SET name = ?, nickname = ? WHERE id = ?",
                "😀😀😀😀😀", "😀".repeat(20), childId);

        assertThat(jdbc.queryForObject("SELECT char_length(name) FROM children WHERE id = ?", Integer.class, childId))
                .isEqualTo(5);
        assertThat(jdbc.queryForObject("SELECT char_length(nickname) FROM children WHERE id = ?", Integer.class, childId))
                .isEqualTo(20);
    }

    @Test
    void databaseAcceptsMaximumArrayAndCharacterLengths() {
        var childId = storedChild(account());

        jdbc.update("""
                UPDATE children SET character_id = repeat('a', 64),
                    interests = ARRAY['a','b','c','d','e','f','g','h','i','j']
                WHERE id = ?
                """, childId);

        var child = repository.findById(childId).orElseThrow();
        assertThat(child.characterId()).hasSize(64);
        assertThat(child.interests()).containsExactly("a", "b", "c", "d", "e", "f", "g", "h", "i", "j");
    }

    private UUID account() {
        var id = UUID.randomUUID();
        jdbc.update("INSERT INTO accounts (id, email) VALUES (?, ?)", id, id + "@example.invalid");
        return id;
    }

    private CreateChildRequest profile(List<String> interests) {
        return new CreateChildRequest("가나", "별이", LocalDate.of(2020, 5, 12),
                ChildView.Gender.FEMALE, interests, "test-character");
    }

    private UUID storedChild(UUID accountId) {
        var childId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO children (id, account_id, name, nickname, birth_date, gender, character_id)
                VALUES (?, ?, '가나', '별이', DATE '2020-05-12', 'FEMALE', 'test-character')
                """, childId, accountId);
        return childId;
    }
}
