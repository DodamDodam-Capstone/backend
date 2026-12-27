package com.dodamdodam.backend.auth.session;

import com.dodamdodam.backend.TestcontainersConfiguration;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.annotation.Order;
import org.springframework.core.convert.ConversionService;
import org.springframework.core.convert.support.DefaultConversionService;
import org.springframework.core.serializer.support.DeserializingConverter;
import org.springframework.core.serializer.support.SerializingConverter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.session.SaveMode;
import org.springframework.session.Session;
import org.springframework.session.config.SessionRepositoryCustomizer;
import org.springframework.session.jdbc.JdbcIndexedSessionRepository;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 주 저장소와 검증 reader가 Boot 속성·변환 서비스 우선순위·customizer 순서를 공유하는지 확인한다. */
@Import({TestcontainersConfiguration.class, StoredSessionConfigurationTests.Configuration.class})
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.session.jdbc.cleanup-cron=-", "spring.session.jdbc.table-name=validation_sessions"})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class StoredSessionConfigurationTests {

    private static final String QUERY = """
            SELECT S.PRIMARY_ID, S.SESSION_ID, S.CREATION_TIME, S.LAST_ACCESS_TIME, S.MAX_INACTIVE_INTERVAL,
                   SA.ATTRIBUTE_NAME, SA.ATTRIBUTE_BYTES
            FROM %TABLE_NAME% S LEFT JOIN %TABLE_NAME%_ATTRIBUTES SA ON S.PRIMARY_ID = SA.SESSION_PRIMARY_ID
            WHERE S.SESSION_ID = ?
            """;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private JdbcIndexedSessionRepository sessions;
    @Autowired private AuthenticatedSessionService authentication;
    @Autowired private PlatformTransactionManager transactions;

    @BeforeEach
    void prepare() {
        // Flyway 기본 스키마를 테스트 전용 설정명으로 옮기며 기본 테이블은 남기지 않는다.
        if (Boolean.TRUE.equals(jdbc.queryForObject("SELECT to_regclass('validation_sessions') IS NULL", Boolean.class))) {
            jdbc.execute("ALTER TABLE SPRING_SESSION RENAME TO validation_sessions");
            jdbc.execute("ALTER TABLE SPRING_SESSION_ATTRIBUTES RENAME TO validation_sessions_attributes");
        }
        jdbc.update("DELETE FROM validation_sessions");
        jdbc.update("DELETE FROM session_security");
        jdbc.update("DELETE FROM accounts");
    }

    /** 두 경로가 사용자 직렬화와 마지막 customizer의 조회 조건을 그대로 사용한다. */
    @Test
    void sharesTheConfiguredTableSerializationAndOrderedQueryCustomizersWithoutWriting() {
        var fixture = authenticated();
        var before = jdbc.queryForMap("SELECT * FROM validation_sessions WHERE SESSION_ID = ?", fixture.id());
        var attributes = attributes();
        Session outside = authentication.requireCurrentStoredSession(fixture.id(), fixture.context());
        assertThat(outside.<String>getAttribute("hidden-marker")).isNull();

        new TransactionTemplate(transactions).executeWithoutResult(_ -> {
            Session inside = authentication.requireCurrentStoredSession(fixture.id(), fixture.context());
            assertThat(inside.<UUID>getAttribute(AuthenticatedSessionService.ACCOUNT_ID)).isEqualTo(fixture.context().accountId());
            assertThat(inside.<String>getAttribute("hidden-marker")).isNull();
            Session locked = authentication.requireCurrentStoredSessionWithKeyShare(fixture.id(), fixture.context());
            assertThat(locked.<UUID>getAttribute(AuthenticatedSessionService.ACCOUNT_ID)).isEqualTo(fixture.context().accountId());
            assertThat(locked.<String>getAttribute("hidden-marker")).isNull();
        });

        assertThat(jdbc.queryForMap("SELECT * FROM validation_sessions WHERE SESSION_ID = ?", fixture.id())).isEqualTo(before);
        assertThat(attributes()).isEqualTo(attributes);
    }

    /** 설정된 테이블에서도 삭제된 세션은 기존 인증 오류로 거부한다. */
    @Test
    void rejectsDeletionFromTheConfiguredSessionTable() {
        var fixture = authenticated();
        sessions.deleteById(fixture.id());

        assertThatThrownBy(() -> new TransactionTemplate(transactions).executeWithoutResult(_ ->
                authentication.requireCurrentStoredSessionWithKeyShare(fixture.id(), fixture.context())))
                .isInstanceOf(org.springframework.security.authentication.InsufficientAuthenticationException.class);
    }

    /** 접근 시각뿐 아니라 저장된 속성도 비교하여 숨은 쓰기를 검출한다. */
    private List<java.util.Map<String, Object>> attributes() {
        return jdbc.queryForList("SELECT ATTRIBUTE_NAME, encode(ATTRIBUTE_BYTES, 'hex') AS bytes FROM validation_sessions_attributes ORDER BY ATTRIBUTE_NAME");
    }

    /** 원래 Spring Session 저장 경로로 합성 인증 정보를 준비한다. */
    private Fixture authenticated() {
        var current = new AuthenticatedSession(UUID.randomUUID(), UUID.randomUUID());
        jdbc.update("INSERT INTO accounts (id, email) VALUES (?, ?)", current.accountId(), current.accountId() + "@example.invalid");
        jdbc.update("INSERT INTO session_security (id, account_id, session_version) VALUES (?, ?, 0)", current.securityContextId(), current.accountId());
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(current.accountId().toString(), null,
                List.of(new SimpleGrantedAuthority("ROLE_USER"))));
        Session session = sessions.createSession();
        session.setMaxInactiveInterval(Duration.ofSeconds(-1));
        session.setAttribute(AuthenticatedSessionService.ACCOUNT_ID, current.accountId());
        session.setAttribute(AuthenticatedSessionService.SECURITY_CONTEXT_ID, current.securityContextId());
        session.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY, context);
        session.setAttribute("hidden-marker", "must-be-filtered");
        return new Fixture(session.getId(), current);
    }

    private record Fixture(String id, AuthenticatedSession context) { }

    @TestConfiguration(proxyBeanMethods = false)
    static class Configuration {

        /** 전용 변환 서비스가 일반 변환 서비스보다 우선되는 조건을 만든다. */
        @Bean("springSessionConversionService")
        ConversionService sessionConversion() {
            return prefixedConversion((byte) 42);
        }

        @Bean("conversionService")
        ConversionService genericConversion() {
            return prefixedConversion((byte) 43);
        }

        @Bean
        @Order(10)
        SessionRepositoryCustomizer<JdbcIndexedSessionRepository> earlierQuery() {
            return repository -> repository.setGetSessionQuery(QUERY + " AND FALSE");
        }

        @Bean
        @Order(20)
        SessionRepositoryCustomizer<JdbcIndexedSessionRepository> finalQuery() {
            return repository -> {
                repository.setGetSessionQuery(QUERY + " AND SA.ATTRIBUTE_NAME IS DISTINCT FROM 'hidden-marker'");
                repository.setSaveMode(SaveMode.ON_GET_ATTRIBUTE);
            };
        }

        /** 기본 Java 직렬화와 호환되지 않는 값으로 변환 서비스 선택 오류를 검출한다. */
        private ConversionService prefixedConversion(byte prefix) {
            var conversion = new DefaultConversionService();
            var serialize = new SerializingConverter();
            var deserialize = new DeserializingConverter();
            conversion.addConverter(Object.class, byte[].class, value -> {
                byte[] bytes = serialize.convert(value);
                byte[] encoded = new byte[bytes.length + 1];
                encoded[0] = prefix;
                System.arraycopy(bytes, 0, encoded, 1, bytes.length);
                return encoded;
            });
            conversion.addConverter(byte[].class, Object.class, bytes -> {
                if (bytes.length == 0 || bytes[0] != prefix) {
                    throw new IllegalArgumentException("직렬화 설정이 일치하지 않습니다.");
                }
                return deserialize.convert(Arrays.copyOfRange(bytes, 1, bytes.length));
            });
            return conversion;
        }
    }
}
