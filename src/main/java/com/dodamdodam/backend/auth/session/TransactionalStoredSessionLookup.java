package com.dodamdodam.backend.auth.session;

import java.sql.Connection;
import org.jspecify.annotations.NullMarked;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.config.ConfigurableBeanFactory;
import org.springframework.core.convert.ConversionService;
import org.springframework.core.convert.support.GenericConversionService;
import org.springframework.core.serializer.support.DeserializingConverter;
import org.springframework.core.serializer.support.SerializingConverter;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.session.Session;
import org.springframework.session.config.SessionRepositoryCustomizer;
import org.springframework.session.jdbc.JdbcIndexedSessionRepository;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionOperations;

/** 업무 잠금을 보유한 검증은 추가 커넥션이나 만료 세션 삭제 없이 실행한다. */
@Component
public class TransactionalStoredSessionLookup {

    private final JdbcIndexedSessionRepository reader;
    private final JdbcTemplate jdbc;
    private final String keyShareQuery;

    /** 주 저장소와 설정을 맞추며 선택적 변환 Bean의 부재는 기본 직렬화로 처리한다. */
    public TransactionalStoredSessionLookup(JdbcTemplate jdbc, ConfigurableBeanFactory beans,
            @SuppressWarnings("SpringJavaInjectionPointsAutowiringInspection")
            @Qualifier("springSessionConversionService") ObjectProvider<ConversionService> sessionConversion,
            @Qualifier("conversionService") ObjectProvider<ConversionService> generalConversion,
            ObjectProvider<SessionRepositoryCustomizer<JdbcIndexedSessionRepository>> customizers) {
        this.jdbc = jdbc;
        var configuredReader = new ReadOnlySessionRepository(jdbc);
        configuredReader.setConversionService(sessionConversion.getIfAvailable(() -> generalConversion.getIfAvailable(
                () -> defaultConversionService(beans.getBeanClassLoader()))));
        // Boot의 테이블명 설정도 이 목록에 포함되며 사용자 customizer의 최종 덮어쓰기를 유지한다.
        customizers.orderedStream().forEach(customizer -> customizer.customize(configuredReader));
        reader = configuredReader;
        keyShareQuery = "SELECT SESSION_ID FROM %s WHERE SESSION_ID = ? FOR KEY SHARE".formatted(configuredReader.tableName);
    }

    /** 실제 커넥션이 READ COMMITTED일 때만 동일 Tx에서 재조회하며 만료 세션은 반환하지 않는다. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Session findById(String sessionId) {
        requireReadCommitted();
        return reader.findById(sessionId);
    }

    /** 기존 업무 잠금 뒤 저장 세션 행을 잠가 현재 Tx가 끝날 때까지 물리 삭제와 직렬화한다. */
    @Transactional(propagation = Propagation.MANDATORY)
    boolean lockForKeyShare(String sessionId) {
        requireReadCommitted();
        return !jdbc.queryForList(keyShareQuery, String.class, sessionId).isEmpty();
    }

    /** 실제 JDBC 커넥션의 격리 수준을 확인한다. */
    private void requireReadCommitted() {
        // Spring 메타데이터의 DEFAULT나 SQL로 변경된 격리 수준을 추정하지 않는다.
        jdbc.execute((ConnectionCallback<Void>) connection -> {
            if (connection.getTransactionIsolation() != Connection.TRANSACTION_READ_COMMITTED) {
                throw new AuthStateUnavailableException();
            }
            return null;
        });
    }

    /** Spring Session의 기본 Java 직렬화도 같은 애플리케이션 ClassLoader로 구성한다. */
    private static ConversionService defaultConversionService(ClassLoader classLoader) {
        var conversion = new GenericConversionService();
        conversion.addConverter(Object.class, byte[].class, new SerializingConverter());
        conversion.addConverter(byte[].class, Object.class, new DeserializingConverter(classLoader));
        return conversion;
    }

    private static final class ReadOnlySessionRepository extends JdbcIndexedSessionRepository {

        private String tableName = DEFAULT_TABLE_NAME;

        /** 기존 업무 트랜잭션의 JDBC 연결을 그대로 사용하는 검증 전용 저장소다. */
        private ReadOnlySessionRepository(JdbcTemplate jdbc) {
            super(jdbc, TransactionOperations.withoutTransaction());
        }

        /** 잠금 쿼리도 customizer가 적용한 실제 저장 테이블을 사용한다. */
        @Override
        @NullMarked
        public void setTableName(String tableName) {
            super.setTableName(tableName);
            this.tableName = tableName.trim();
        }

        /** 만료는 조회 실패로만 반환하며 물리 삭제는 원래 Spring Session 저장소에 맡긴다. */
        @Override
        @NullMarked
        public void deleteById(String sessionId) {
            // 업무 롤백 여부가 프레임워크 세션 정리의 커밋을 결정하지 않게 한다.
        }
    }
}
