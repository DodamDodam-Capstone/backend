package com.dodamdodam.backend.home.api;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 계측 프록시의 객체 식별과 JDBC 위임·SQL 집계를 함께 보존한다. */
class HomeSqlRecorderTests {

    @ParameterizedTest
    @EnumSource(ProxyKind.class)
    void proxiesUseTheirOwnIdentityEvenWhenWrappingTheSameDelegate(ProxyKind kind) throws Exception {
        var recorder = new HomeSqlRecorder();
        var connection = mock(Connection.class);
        Object original;
        Object first;
        Object second;
        if (kind == ProxyKind.CONNECTION) {
            original = connection;
            first = recorder.wrap(connection);
            second = recorder.wrap(connection);
        } else if (kind == ProxyKind.STATEMENT) {
            var statement = mock(Statement.class);
            when(connection.createStatement()).thenReturn(statement);
            original = statement;
            first = recorder.wrap(connection).createStatement();
            second = recorder.wrap(connection).createStatement();
        } else {
            var statement = mock(PreparedStatement.class);
            when(connection.prepareStatement("SELECT 1")).thenReturn(statement);
            original = statement;
            first = recorder.wrap(connection).prepareStatement("SELECT 1");
            second = recorder.wrap(connection).prepareStatement("SELECT 1");
        }

        assertThat(first.equals(first)).isTrue();
        assertThat(second.equals(second)).isTrue();
        assertThat(first.equals(null)).isFalse();
        assertThat(first.equals(new Object())).isFalse();
        assertThat(first.equals(original)).isFalse();
        assertThat(original.equals(first)).isFalse();
        assertThat(first.equals(second)).isFalse();
        assertThat(second.equals(first)).isFalse();
        int hash = first.hashCode();
        assertThat(first.hashCode()).isEqualTo(hash).isEqualTo(System.identityHashCode(first));
        assertThat(second.hashCode()).isEqualTo(System.identityHashCode(second));
        var identities = new HashSet<Object>();
        identities.add(first);
        identities.add(second);
        identities.add(original);
        assertThat(identities).hasSize(3).contains(first, second, original);
        assertThat(identities.remove(first)).isTrue();
        assertThat(identities).contains(second, original).doesNotContain(first);
    }

    @Test
    void connectionOperationsAndCloseStillReachTheDelegate() throws Exception {
        var original = mock(Connection.class);
        when(original.getAutoCommit()).thenReturn(false);
        try (var connection = new HomeSqlRecorder().wrap(original)) {
            connection.setAutoCommit(false);
            assertThat(connection.getAutoCommit()).isFalse();
            connection.commit();
            connection.rollback();
        }
        verify(original).setAutoCommit(false);
        verify(original).getAutoCommit();
        verify(original).commit();
        verify(original).rollback();
        verify(original).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void statementOperationsAndCloseStillReachTheDelegate(boolean prepared) throws Exception {
        var original = mock(Connection.class);
        Statement statement = prepared ? mock(PreparedStatement.class) : mock(Statement.class);
        var result = mock(ResultSet.class);
        when(original.createStatement()).thenReturn(statement);
        if (prepared) {
            when(original.prepareStatement("SELECT 1")).thenReturn((PreparedStatement) statement);
            when(((PreparedStatement) statement).executeQuery()).thenReturn(result);
        } else {
            when(statement.executeQuery("SELECT 1")).thenReturn(result);
        }
        try (var connection = new HomeSqlRecorder().wrap(original);
                var wrapped = prepared ? connection.prepareStatement("SELECT 1") : connection.createStatement()) {
            wrapped.setQueryTimeout(3);
            if (prepared) {
                ((PreparedStatement) wrapped).setString(1, "synthetic-value");
                assertThat(((PreparedStatement) wrapped).executeQuery()).isSameAs(result);
            } else {
                assertThat(wrapped.executeQuery("SELECT 1")).isSameAs(result);
            }
        }
        verify(statement).setQueryTimeout(3);
        if (prepared) {
            verify((PreparedStatement) statement).setString(1, "synthetic-value");
            verify((PreparedStatement) statement).executeQuery();
        } else {
            verify(statement).executeQuery("SELECT 1");
        }
        verify(statement).close();
        verify(original).close();
    }

    @Test
    void jdbcExceptionsAreNotWrappedByReflection() throws Exception {
        var original = mock(Connection.class);
        var failure = new SQLException("synthetic-jdbc-failure");
        org.mockito.Mockito.doThrow(failure).when(original).commit();
        try (var connection = new HomeSqlRecorder().wrap(original)) {
            assertThatThrownBy(connection::commit).isSameAs(failure);
        }
        verify(original).close();
    }

    @Test
    void identityOperationsDoNotAddOrRemoveRecordedSql() throws Exception {
        var recorder = new HomeSqlRecorder();
        var original = mock(Connection.class);
        var statement = mock(Statement.class);
        var prepared = mock(PreparedStatement.class);
        when(original.createStatement()).thenReturn(statement);
        when(original.prepareStatement("SELECT * FROM SPRING_SESSION WHERE SESSION_ID = ?")).thenReturn(prepared);
        when(original.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_READ_COMMITTED);
        recorder.start();
        recorder.enterHome();
        try (var connection = recorder.wrap(original);
                var wrapped = connection.createStatement();
                var query = connection.prepareStatement("SELECT * FROM SPRING_SESSION WHERE SESSION_ID = ?")) {
            // 객체 식별 호출은 SQL 실행 전후에도 계측 결과를 바꾸지 않는다.
            for (var proxy : new Object[] {connection, wrapped, query}) {
                assertThat(proxy.equals(proxy)).isTrue();
                assertThat(proxy.hashCode()).isEqualTo(System.identityHashCode(proxy));
            }
            wrapped.executeQuery("SELECT * FROM conversations");
            wrapped.addBatch("UPDATE conversations SET status = 'CLOSING'");
            wrapped.addBatch("UPDATE conversations SET status = 'ENDED'");
            wrapped.executeBatch();
            query.setString(1, "synthetic-session");
            query.executeQuery();
            assertThat(connection.getTransactionIsolation()).isEqualTo(Connection.TRANSACTION_READ_COMMITTED);
        } finally {
            recorder.leaveHome();
            recorder.doFilter(new MockHttpServletRequest("GET", "/api/v1/children/test/home"),
                    new MockHttpServletResponse(), (_, _) -> { });
            recorder.stop();
        }
        assertThat(recorder.counts("INITIAL")).isEqualTo(new HomeSqlRecorder.Counts(3, 0, 1, 1));
        assertThat(recorder.counts("OUTSIDE").total()).isZero();
        verify(statement).close();
        verify(prepared).close();
        verify(original).close();
    }

    private enum ProxyKind { CONNECTION, STATEMENT, PREPARED_STATEMENT }
}
