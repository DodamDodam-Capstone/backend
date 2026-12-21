package com.dodamdodam.backend.conversation.infrastructure;

import com.dodamdodam.backend.conversation.dto.ConversationView;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

/** 실제 저장소를 격리된 PostgreSQL에 연결한다. 일반 검사에서는 작은 표본의 반환 계약만 확인한다. */
class GuardianConversationQueryPlanTests {

    private static final LocalDate FIRST = LocalDate.of(2026, 1, 1);
    private static final UUID ACCOUNT = new UUID(0, 101);
    private static final UUID CHILD = new UUID(0, 201);
    private final JsonMapper json = new JsonMapper();

    @Test
    void keepsExpectedRowsAndOrderAcrossQueryShapes() {
        try (var postgres = new PostgreSQLContainer("postgres:18.6-alpine")) {
            postgres.start();
            try (var source = new SingleConnectionDataSource(postgres.getJdbcUrl(), postgres.getUsername(),
                    postgres.getPassword(), true)) {
                Flyway.configure().dataSource(source).load().migrate();
                var jdbc = new JdbcTemplate(source);
                seed(jdbc, 2, 2, 4);
                // 날짜 변환이 DB 세션의 시간대에 기대지 않는지 확인한다.
                jdbc.execute("SET TIME ZONE 'America/Los_Angeles'");
                var repository = new GuardianConversationRepository(jdbc);
                var first = new UUID(0, 1000);
                var second = new UUID(0, 1001);
                var third = new UUID(0, 1002);
                var fourth = new UUID(0, 1003);
                var page = repository.listEnded(ACCOUNT, CHILD, null, null, null, 0, 3);
                // size=2이면 세 번째 행은 다음 페이지가 있다는 표식이다.
                assertThat(page).extracting(ConversationView::conversationId).containsExactly(fourth, third, second);
                assertThat(repository.listEnded(ACCOUNT, CHILD, null, null, null, 2, 3))
                        .extracting(ConversationView::conversationId).containsExactly(second, first);
                assertThat(repository.listEnded(ACCOUNT, CHILD, FIRST, FIRST, "산책", 0, 3))
                        .extracting(ConversationView::conversationId).containsExactly(second, first);
                assertThat(repository.listEnded(ACCOUNT, CHILD, null, null, "%_!", 0, 3))
                        .extracting(ConversationView::conversationId).containsExactly(first);
                assertThat(repository.listEnded(ACCOUNT, CHILD, null, null, "다른집", 0, 3)).isEmpty();
                assertThat(repository.listEnded(ACCOUNT, new UUID(0, 202), null, null, null, 0, 3)).isEmpty();
            }
        }
        String mode = System.getenv("SCRUM108_MEASURE");
        if ("1".equals(mode) || "compare".equals(mode)) {
            measure("1".equals(mode));
        }
    }

    private void seed(JdbcTemplate jdbc, int children, int days, int turns) {
        // 계정별로 하루 두 개씩 종료한다. 같은 순번의 합성 데이터는 모든 후보에서 동일하다.
        jdbc.update("""
                INSERT INTO accounts(id,email)
                SELECT lpad(to_hex(100+n),32,'0')::uuid, 'sample'||n||'@example.invalid'
                FROM generate_series(1,?) n
                """, children);
        jdbc.update("""
                INSERT INTO children(id,account_id,name,nickname,birth_date,gender,character_id)
                SELECT lpad(to_hex(200+n),32,'0')::uuid,lpad(to_hex(100+n),32,'0')::uuid,
                       '가나','별이',DATE '2020-01-01','FEMALE','test-character'
                FROM generate_series(1,?) n
                """, children);
        jdbc.execute("SET TIME ZONE 'Asia/Seoul'");
        int count = children * days * 2;
        assertThat(jdbc.update("""
                WITH dates AS (
                    SELECT n, i, ?::date + i/2 AS day,
                        (ARRAY['READY','PENDING','FAILED','EMPTY'])[i%4+1] AS state
                    FROM generate_series(1,?) n CROSS JOIN generate_series(0,?-1) i
                ), times AS (
                    SELECT *, day + CASE WHEN i%2=0 THEN time '09:00' ELSE time '23:00' END AS started,
                        CASE WHEN i%2=0 THEN day+time '09:10' ELSE day+1+time '00:00' END AS requested
                    FROM dates
                )
                INSERT INTO conversations(id,child_id,client_request_id,service_date,scheduled_end_at,status,
                    started_at,end_requested_at,end_reason,ended_at,summary_status,title,topic,summary,
                    summary_started_at,summary_deadline_at,summary_completed_at,summary_error_code)
                SELECT lpad(to_hex(1000*n+i),32,'0')::uuid,lpad(to_hex(200+n),32,'0')::uuid,
                    md5('request-'||n||'-'||i)::uuid,day,day+1,'ENDED',started,requested,
                    CASE WHEN i%2=0 THEN 'MANUAL' ELSE 'MIDNIGHT' END,requested+interval '1 second',state,
                    CASE WHEN state='READY' THEN '공원 산책 '||i END,
                    CASE WHEN state='READY' THEN '자연관찰 '||i END,
                    CASE WHEN state='READY' THEN '나비를 보았어요 '||i END,
                    CASE WHEN state!='EMPTY' THEN requested+interval '1 second' END,
                    CASE WHEN state!='EMPTY' THEN requested+interval '61 seconds' END,
                    CASE WHEN state='READY' THEN requested+interval '4 seconds'
                         WHEN state='FAILED' THEN requested+interval '61 seconds' END,
                    CASE WHEN state='FAILED' THEN 'AI_TIMEOUT' END
                FROM times ORDER BY i,n
                """, FIRST, children, days * 2)).isEqualTo(count);
        assertThat(jdbc.update("""
                INSERT INTO conversation_turns(id,conversation_id,client_request_id,request_hash,sequence,status,
                    child_text,child_text_visibility,reply_text,reply_text_visibility,
                    created_at,completed_at,processing_deadline_at,error_code)
                SELECT md5(id::text||'-'||s)::uuid,id,md5('turn-'||id||'-'||s)::uuid,repeat('a',64),s,
                    CASE WHEN s%10=0 THEN 'FAILED' ELSE 'SUCCEEDED' END,
                    CASE WHEN s%5=0 THEN NULL WHEN id=? AND s=1 THEN '희귀단어 %_!'
                         WHEN child_id=? AND s=1 THEN '다른집' ELSE '산책하면서 별빛길을 따라 걸었어 '||s END,
                    CASE WHEN s%5=0 THEN 'OMITTED' ELSE 'VISIBLE' END,
                    CASE WHEN s%10!=0 THEN '산책 중 어떤 풍경이 보였어 '||s END,
                    CASE WHEN s%10=0 THEN 'OMITTED' ELSE 'REDACTED' END,
                    started_at+s*interval '2 seconds',started_at+s*interval '2 seconds'+interval '1 second',
                    started_at+s*interval '2 seconds'+interval '60 seconds',
                    CASE WHEN s%10=0 THEN 'AI_UPSTREAM_FAILED' END
                FROM conversations CROSS JOIN generate_series(1,?) s WHERE summary_status!='EMPTY'
                ORDER BY started_at,s,child_id
                """, new UUID(0, 1000), new UUID(0, 202), turns)).isEqualTo(count * 3 / 4 * turns);
        jdbc.execute("ANALYZE");
    }

    // 실행계획은 테스트 전용 DB에서만 수집한다. 기본 CI에서는 시간이나 노드 이름을 단언하지 않는다.
    private void measure(boolean includeIndexTrials) {
        try (var postgres = new PostgreSQLContainer("postgres:18.6-alpine")) {
            postgres.start();
            // 값 없는 GENERIC_PLAN은 단순 프로토콜로, 실제 바인딩을 쓰는 준비문은 확장 프로토콜로 보낸다.
            String url = postgres.getJdbcUrl();
            url += (url.contains("?") ? "&" : "?") + "preferQueryMode=extendedForPrepared&prepareThreshold=1";
            try (var source = new SingleConnectionDataSource(url, postgres.getUsername(), postgres.getPassword(), true)) {
                Flyway.configure().dataSource(source).load().migrate();
                var jdbc = new JdbcTemplate(source);
                seed(jdbc, 10, 180, 40);
                // compare 모드는 운영과 같은 기존 스키마로만 비교한다.
                if (includeIndexTrials) {
                    jdbc.execute("CREATE EXTENSION IF NOT EXISTS pg_trgm");
                }
                jdbc.execute("SET plan_cache_mode = force_custom_plan");
                System.out.println("MEASURE server " + jdbc.queryForMap("""
                        SELECT current_setting('server_version') AS version, datctype AS locale,
                            current_setting('shared_buffers') AS buffers, extversion
                        FROM pg_database LEFT JOIN pg_extension ON extname='pg_trgm' WHERE datname=current_database()
                        """));
                Map<String, List<?>> expected = new HashMap<>();
                var variants = includeIndexTrials ? List.of("base", "date", "range", "scope", "turngin", "gin")
                        : List.of("base", "scope", "coalesce", "pr", "live");
                for (String variant : variants) {
                    jdbc.execute("BEGIN");
                    try {
                        candidate(jdbc, variant);
                        var capture = new Capture(source, variant);
                        var repo = new GuardianConversationRepository(capture);
                        for (var q : cases()) {
                            var rows = repo.listEnded(ACCOUNT, CHILD, q.from(), q.to(), q.word(), q.offset(), 21);
                            checkAndMeasure(jdbc, capture, variant, q.name(), rows, expected);
                        }
                        var id = new UUID(0, 1000);
                        checkAndMeasure(jdbc, capture, variant, "detail",
                                repo.findEnded(ACCOUNT, CHILD, id).stream().toList(), expected);
                        checkAndMeasure(jdbc, capture, variant, "cursor",
                                repo.listEndedTurns(ACCOUNT, CHILD, id, 20, 21), expected);
                        if (!includeIndexTrials) {
                            measureGeneric(jdbc, repo, variant, expected);
                        }
                    } finally {
                        jdbc.execute("ROLLBACK");
                    }
                }
                if (includeIndexTrials) {
                    measureWrites(jdbc);
                } else {
                    verifySkewedSearch(jdbc, source);
                }
            }
        }
    }

    // 실험용 DB에서 대화 90%를 한 아이에게 배정해 무결과 검색의 반복 접근을 검출한다.
    private void verifySkewedSearch(JdbcTemplate jdbc, SingleConnectionDataSource source) {
        assertThat(jdbc.update("UPDATE conversations SET child_id=? WHERE child_id > ? AND child_id < ?",
                CHILD, CHILD, new UUID(0, 210))).isEqualTo(2880);
        jdbc.execute("ANALYZE conversations");
        for (String mode : List.of("force_custom_plan", "force_generic_plan")) {
            jdbc.execute("SET plan_cache_mode = " + mode);
            long baseline = searchBlocks(jdbc, source, "base");
            long live = searchBlocks(jdbc, source, "live");
            // 노드 이름이나 시간 대신 같은 데이터에서 기존 SQL 대비 버퍼 접근 폭증을 검사한다.
            assertThat(live).as("%s shared blocks (baseline %s)", mode, baseline)
                    .isBetween(1L, 2 * baseline);
        }
    }

    private long searchBlocks(JdbcTemplate jdbc, SingleConnectionDataSource source, String variant) {
        var capture = new Capture(source, variant);
        var repo = new GuardianConversationRepository(capture);
        assertThat(repo.listEnded(ACCOUNT, CHILD, null, null, "무결과", 0, 21)).isEmpty();
        // EXPLAIN 자체가 아닌 저장소 SELECT의 준비문을 실행해야 일반 계획도 검증할 수 있다.
        jdbc.execute("PREPARE skew AS " + capture.parameterized());
        try {
            assertThat(capture.args).containsExactly("%무결과%", ACCOUNT, CHILD, null, null, null, null, 21, 0L);
            String statement = "EXECUTE skew('%무결과%', '" + ACCOUNT + "', '" + CHILD + "', "
                    + "NULL, NULL, NULL, NULL, 21, 0)";
            var plan = explain(jdbc, statement).get("Plan");
            assertThat(plan.get("Actual Rows").asInt()).isZero();
            long blocks = plan.get("Shared Hit Blocks").asLong() + plan.get("Shared Read Blocks").asLong();
            System.out.printf("MEASURE skew %s %s %s%n", variant, blocks, nodes(plan));
            return blocks;
        } finally {
            jdbc.execute("DEALLOCATE skew");
        }
    }

    private void measureGeneric(JdbcTemplate jdbc, GuardianConversationRepository repo, String variant,
                                Map<String, List<?>> expected) {
        // GENERIC_PLAN 자체에는 실행 시간이 없다. 서버 준비문을 실제로 재사용한 JDBC 왕복을 별도로 잰다.
        jdbc.execute("SET LOCAL plan_cache_mode = force_generic_plan");
        String executions = "SELECT coalesce(sum(generic_plans),0) FROM pg_prepared_statements "
                + "WHERE statement LIKE 'SELECT %' AND statement LIKE '%AS search(pattern)%'";
        for (var q : cases()) {
            if (!List.of("first", "day", "rare", "none", "common", "weekQ", "deepQ").contains(q.name())) {
                continue;
            }
            var times = new ArrayList<Long>();
            // null 바인딩에서 값 바인딩으로 바뀌면 드라이버가 준비문을 교체할 수 있다.
            for (int i = 0; i < 2; i++) {
                repo.listEnded(ACCOUNT, CHILD, q.from(), q.to(), q.word(), q.offset(), 21);
            }
            long before = jdbc.queryForObject(executions, Long.class);
            for (int i = 0; i < 5; i++) {
                long start = System.nanoTime();
                var rows = repo.listEnded(ACCOUNT, CHILD, q.from(), q.to(), q.word(), q.offset(), 21);
                long elapsed = System.nanoTime() - start;
                assertThat(rows.equals(expected.get(q.name()))).as("generic %s %s", variant, q.name()).isTrue();
                times.add(elapsed);
            }
            assertThat(jdbc.queryForObject(executions, Long.class) - before).as(q.name()).isEqualTo(5);
            times.sort(Long::compare);
            System.out.printf("MEASURE jdbc %s %s %s%n", variant, q.name(), times.get(2) / 1_000_000.0);
        }
    }

    private record Query(String name, LocalDate from, LocalDate to, String word, int offset) { }

    private List<Query> cases() {
        var week = FIRST.plusDays(6);
        return List.of(
                new Query("first", null, null, null, 0),
                new Query("deep", null, null, null, 320),
                new Query("day", FIRST, FIRST, null, 0),
                new Query("week", FIRST, week, null, 0),
                new Query("full", FIRST, FIRST.plusDays(179), null, 0),
                new Query("from", FIRST.plusDays(173), null, null, 0),
                new Query("to", null, week, null, 0),
                new Query("title", null, null, "공원", 0),
                new Query("topic", null, null, "자연관찰", 0),
                new Query("summary", null, null, "나비를", 0),
                new Query("short1", null, null, "별", 0),
                new Query("short2", null, null, "별빛", 0),
                new Query("child", null, null, "별빛길", 0),
                new Query("reply", null, null, "풍경이", 0),
                new Query("common", null, null, "산책", 0),
                new Query("rare", null, null, "희귀단어", 0),
                new Query("miss1", null, null, "봄", 0),
                new Query("miss2", null, null, "봄날", 0),
                new Query("none", null, null, "무결과", 0),
                new Query("literal", null, null, "%_!", 0),
                new Query("foreign", null, null, "다른집", 0),
                new Query("weekQ", FIRST, week, "희귀단어", 0),
                new Query("oneDayQ", FIRST, FIRST, "산책", 0),
                new Query("emptyDay", FIRST.minusDays(1), FIRST.minusDays(1), "산책", 0),
                new Query("upper", null, LocalDate.of(9999, 12, 31), "산책", 0),
                new Query("nextQ", null, null, "산책", 20),
                new Query("deepQ", null, null, "산책", 240));
    }

    private void candidate(JdbcTemplate jdbc, String variant) {
        if ("date".equals(variant)) {
            jdbc.execute("""
                    CREATE INDEX bench_date ON conversations(child_id, service_date, started_at DESC, id DESC)
                    WHERE status='ENDED'
                    """);
        } else if ("gin".equals(variant)) {
            for (var column : List.of("title", "topic", "summary")) {
                jdbc.execute("CREATE INDEX bench_" + column + " ON conversations USING gin (" + column
                        + " gin_trgm_ops) WHERE status='ENDED' AND summary_status='READY'");
            }
        }
        if ("gin".equals(variant) || "turngin".equals(variant)) {
            for (var side : List.of("child", "reply")) {
                jdbc.execute("CREATE INDEX bench_" + side + " ON conversation_turns USING gin (" + side
                        + "_text gin_trgm_ops) WHERE " + side + "_text_visibility IN ('VISIBLE','REDACTED')");
            }
        }
        System.out.println("MEASURE size " + variant + " " + jdbc.queryForList("""
                SELECT relname, pg_relation_size(oid) AS bytes FROM pg_class
                WHERE relname LIKE 'bench_%' OR relname IN ('ix_conversations_child_started','uq_turn_sequence')
                ORDER BY relname
                """));
    }

    // 저장소가 실제로 바인딩한 패턴과 날짜를 보존한다. live와 STEP 3의 range는 같은 날짜 조건을 쓴다.
    private static final class Capture extends JdbcTemplate {
        private final String variant;
        private String sql;
        private Object[] args;

        Capture(SingleConnectionDataSource source, String variant) {
            super(source);
            this.variant = variant;
        }

        @Override
        public <T> List<T> query(String statement, RowMapper<T> mapper, Object... values) {
            sql = statement;
            args = values.clone();
            if (statement.contains("AS search(pattern)") && !"live".equals(variant) && !"range".equals(variant)) {
                int from = statement.indexOf("AND (?::date IS NULL");
                int search = statement.indexOf("AND (search.pattern IS NULL");
                assertThat(from).isPositive();
                assertThat(search).isGreaterThan(from);
                assertThat(values).hasSize(9);
                String dates = "AND (?::date IS NULL OR c.service_date >= ?::date) "
                        + "AND (?::date IS NULL OR c.service_date <= ?::date) ";
                if ("coalesce".equals(variant) || "pr".equals(variant)) {
                    // 34f20d0의 무한대 경계와 내부 OFFSET 효과를 분리한다.
                    dates = """
                            AND c.started_at >= COALESCE(?::date::timestamp AT TIME ZONE 'Asia/Seoul', '-infinity'::timestamptz)
                            AND c.started_at < COALESCE((?::date + 1)::timestamp AT TIME ZONE 'Asia/Seoul', 'infinity'::timestamptz)
                            """;
                    args = new Object[] {values[0], values[1], values[2], values[3], values[5], values[7], values[8]};
                }
                sql = statement.substring(0, from) + dates + statement.substring(search);
            }
            if (("scope".equals(variant) || "pr".equals(variant)) && sql.contains("AS search(pattern)")) {
                // 상관 서브쿼리가 전체 발화 해시로 바뀌지 않도록 제한하는 비교 실험이다.
                int end = sql.lastIndexOf("))", sql.indexOf("ORDER BY c.started_at"));
                assertThat(end).isPositive();
                sql = sql.substring(0, end) + " OFFSET 0 " + sql.substring(end);
            }
            return super.query(sql, mapper, args);
        }

        String parameterized() {
            int index = 0;
            String statement = sql;
            while (statement.contains("?")) {
                statement = statement.replaceFirst("\\?", "\\$" + ++index);
            }
            assertThat(index).isEqualTo(args.length);
            return statement;
        }
    }

    private void checkAndMeasure(JdbcTemplate jdbc, Capture capture, String variant, String name,
                                 List<?> rows, Map<String, List<?>> expected) {
        if ("base".equals(variant)) {
            expected.put(name, rows);
        } else {
            assertThat(rows.equals(expected.get(name))).as("%s %s ordered rows", variant, name).isTrue();
        }
        if ("day".equals(name)) {
            if ("base".equals(variant)) {
                assertThat(capture.sql).contains("c.service_date").doesNotContain("OFFSET 0");
            }
            if ("range".equals(variant) || "live".equals(variant)) {
                assertThat(capture.sql).contains("c.started_at >=", "c.started_at <").doesNotContain("c.service_date");
            }
            if ("scope".equals(variant) || "pr".equals(variant)) {
                assertThat(capture.sql).contains(" OFFSET 0 ");
            }
            // GENERIC_PLAN은 인수에 의존하지 않는 계획만 보여 준다. 실행 시간은 실제 바인딩으로만 잰다.
            var generic = jdbc.queryForObject("EXPLAIN (GENERIC_PLAN, FORMAT JSON) " + capture.parameterized(), String.class);
            System.out.println("MEASURE generic " + variant + " " + nodes(json.readTree(generic).get(0).get("Plan")));
        }
        sample(jdbc, variant, name, rows.size(), capture.sql, capture.args);
    }

    private JsonNode explain(JdbcTemplate jdbc, String sql, Object... args) {
        String plan = jdbc.queryForObject("EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) " + sql, String.class, args);
        return json.readTree(plan).get(0);
    }

    private void sample(JdbcTemplate jdbc, String variant, String name, int count, String sql, Object... args) {
        var runs = new ArrayList<JsonNode>();
        for (int i = -2; i < 5; i++) {
            var result = explain(jdbc, sql, args);
            assertThat(result.get("Plan").get("Actual Rows").asInt()).isEqualTo(count);
            if (i >= 0) {
                runs.add(result);
            }
        }
        runs.sort(Comparator.comparingDouble(node -> node.get("Execution Time").asDouble()));
        var plan = runs.get(2).get("Plan");
        if (("pr".equals(variant) || "scope".equals(variant)) && "none".equals(name)) {
            // 기존 대화별 조회 후보가 균등 표본에서 검사하던 발화 상한도 계속 검증한다.
            assertThat(turnsExamined(plan)).as("examined turns for one child").isBetween(1L, 10_800L);
        }
        // 쿼리와 필터 원문을 제외한 중앙 실행의 통계만 출력한다.
        System.out.printf("MEASURE read %s %s %d %s %s %s %s %s %s %s%n", variant, name, count,
                runs.get(2).get("Execution Time"), runs.getFirst().get("Execution Time"), runs.getLast().get("Execution Time"),
                plan.get("Shared Hit Blocks"), plan.get("Shared Read Blocks"), plan.get("Temp Written Blocks"), nodes(plan));
    }

    private long turnsExamined(JsonNode node) {
        if ("conversation_turns".equals(node.path("Relation Name").asString(""))) {
            double rows = node.path("Actual Rows").asDouble(0) + node.path("Rows Removed by Filter").asDouble(0)
                    + node.path("Rows Removed by Index Recheck").asDouble(0);
            return Math.round(rows * node.get("Actual Loops").asDouble());
        }
        long total = 0;
        for (var child : node.path("Plans")) {
            total += turnsExamined(child);
        }
        return total;
    }

    private String nodes(JsonNode node) {
        var result = new StringBuilder(node.path("Index Name").asString(node.get("Node Type").asString()));
        if (node.has("Actual Loops")) {
            result.append('(').append(node.get("Actual Rows")).append('x').append(node.get("Actual Loops"))
                    .append('-').append(node.path("Rows Removed by Filter").asInt(0)).append(')');
        }
        for (var child : node.path("Plans")) {
            result.append(' ').append(nodes(child));
        }
        return result.toString();
    }

    private void measureWrites(JdbcTemplate jdbc) {
        // 읽기 측정을 마친 뒤 별도 아이 500명에게 진행 중 대화를 하나씩 만들고 접수와 완료를 분리한다.
        jdbc.execute("""
                INSERT INTO accounts(id,email)
                SELECT md5('writer'||n)::uuid,'writer'||n||'@example.invalid' FROM generate_series(1,500) n
                """);
        jdbc.execute("""
                INSERT INTO children(id,account_id,name,nickname,birth_date,gender,character_id)
                SELECT md5('child'||n)::uuid,md5('writer'||n)::uuid,'가나','별이',DATE '2020-01-01','FEMALE','test-character'
                FROM generate_series(1,500) n
                """);
        jdbc.execute("""
                INSERT INTO conversations(id,child_id,client_request_id,service_date,scheduled_end_at,status,started_at,summary_status)
                SELECT md5('active'||n)::uuid,md5('child'||n)::uuid,gen_random_uuid(),DATE '2026-07-01',
                    TIMESTAMPTZ '2026-07-02 00:00+09','ACTIVE',TIMESTAMPTZ '2026-07-01 09:00+09','NOT_STARTED'
                FROM generate_series(1,500) n
                """);
        jdbc.execute("ANALYZE conversations");
        for (var variant : List.of("base", "date", "turngin", "gin")) {
            // 직전 롤백이 남긴 불필요한 행 버전을 다음 후보가 읽지 않게 한다.
            jdbc.execute("VACUUM ANALYZE conversation_turns");
            jdbc.execute("BEGIN");
            try {
                candidate(jdbc, variant);
                for (int i = 1; i <= 7; i++) {
                    var insert = explain(jdbc, """
                            INSERT INTO conversation_turns(id,conversation_id,client_request_id,request_hash,sequence,status,
                                child_text_visibility,reply_text_visibility,created_at,processing_deadline_at)
                            SELECT gen_random_uuid(),id,gen_random_uuid(),repeat('b',64),?,'PROCESSING','OMITTED','OMITTED',
                                started_at+?*interval '2 seconds',started_at+?*interval '2 seconds'+interval '1 minute'
                            FROM conversations WHERE status='ACTIVE' RETURNING sequence
                            """, i, i, i);
                    var update = explain(jdbc, """
                            UPDATE conversation_turns SET status='SUCCEEDED',completed_at=created_at+interval '1 second',
                                child_text='산책하면서 별빛길을 따라 걸었어',child_text_visibility='VISIBLE',
                                reply_text='산책 중 어떤 풍경이 보였어',reply_text_visibility='REDACTED'
                            WHERE status='PROCESSING' RETURNING sequence
                            """);
                    for (var result : List.of(insert, update)) {
                        assertThat(result.get("Plan").get("Actual Rows").asInt()).isEqualTo(500);
                    }
                    if (i > 2) {
                        System.out.printf("MEASURE write %s %s %s%n", variant,
                                insert.get("Execution Time"), update.get("Execution Time"));
                    }
                }
            } finally {
                jdbc.execute("ROLLBACK");
            }
        }
    }
}
