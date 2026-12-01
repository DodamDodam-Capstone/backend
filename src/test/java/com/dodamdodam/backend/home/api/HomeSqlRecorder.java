package com.dodamdodam.backend.home.api;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.core.Ordered;

/** 테스트 전용으로 SQL 템플릿만 세며 파라미터·결과·세션 ID를 기록하지 않는다. */
final class HomeSqlRecorder implements Filter, Ordered {
    private final List<Entry> entries = new CopyOnWriteArrayList<>();
    private final ThreadLocal<String> phase = new ThreadLocal<>();
    private final AtomicInteger calls = new AtomicInteger();
    private volatile boolean enabled;
    private volatile CountDownLatch completed = new CountDownLatch(0);

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE;
    }

    /** SQL 테스트 문맥에만 등록해 본문 전송 뒤 외곽 세션 정리까지 계측 완료를 기다린다. */
    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        boolean measured = enabled && request instanceof HttpServletRequest http
                && http.getMethod().equals("GET") && http.getRequestURI().matches("/api/v1/children/[^/]+/home");
        try {
            chain.doFilter(request, response);
        } finally {
            if (measured) {
                completed.countDown();
            }
        }
    }

    void start() {
        entries.clear();
        calls.set(0);
        completed = new CountDownLatch(1);
        enabled = true;
    }

    void stop() {
        try {
            if (!completed.await(10, TimeUnit.SECONDS)) {
                throw new AssertionError("HTTP 필터 체인의 SQL 계측이 끝나지 않았습니다.");
            }
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new AssertionError(failure);
        } finally {
            enabled = false;
        }
    }

    void enterHome() {
        phase.set(calls.incrementAndGet() == 1 ? "INITIAL" : "RECHECK");
    }

    void leaveHome() {
        phase.remove();
    }

    int homeCalls() {
        return calls.get();
    }

    Counts counts(String selected) {
        var sql = entries.stream().filter(entry -> entry.phase().equals(selected)).map(Entry::sql).toList();
        long session = sql.stream().filter(query -> query.startsWith("SELECT") && query.contains("SPRING_SESSION")).count();
        long business = sql.stream().filter(query -> business(query, selected)).count();
        long auth = sql.stream().filter(query -> !business(query, selected)
                && (query.contains("SESSION_SECURITY") || query.contains("FROM ACCOUNTS"))).count();
        return new Counts(business, auth, session, sql.size() - business - auth - session);
    }

    long occurrences(String selected, String fragment) {
        return entries.stream().filter(entry -> entry.phase().equals(selected) && entry.sql().contains(fragment)).count();
    }

    Connection wrap(Connection original) {
        return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {Connection.class},
                (proxy, method, args) -> {
                    var result = invoke(proxy, original, method, args);
                    // 현재 PG JDBC의 이 호출은 내부 SHOW를 직접 실행하므로 Statement proxy와 중복되지 않는다.
                    if (method.getName().equals("getTransactionIsolation")) {
                        record("SHOW TRANSACTION ISOLATION LEVEL");
                    }
                    return result instanceof Statement statement
                            ? wrapStatement(statement, args != null && args.length > 0 && args[0] instanceof String query ? query : "")
                            : result;
                });
    }

    private Statement wrapStatement(Statement original, String preparedSql) {
        Class<?> api = original instanceof PreparedStatement ? PreparedStatement.class : Statement.class;
        var batch = new ArrayList<String>();
        return (Statement) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {api}, (proxy, method, args) -> {
            String query = args != null && args.length > 0 && args[0] instanceof String text ? text : preparedSql;
            if (method.getName().equals("addBatch")) {
                batch.add(query);
            }
            if (method.getName().startsWith("execute")) {
                if (method.getName().contains("Batch")) {
                    batch.forEach(this::record);
                    batch.clear();
                } else {
                    record(query);
                }
            }
            return invoke(proxy, original, method, args);
        });
    }

    private void record(String sql) {
        if (enabled) {
            entries.add(new Entry(phase.get() == null ? "OUTSIDE" : phase.get(),
                    sql.toUpperCase(Locale.ROOT).replaceAll("\\s+", " ").trim()));
        }
    }

    private boolean business(String sql, String selected) {
        return sql.contains("CONVERSATIONS") || sql.contains("CONVERSATION_TURNS")
                || sql.contains("CONVERSATION_SESSION_LINKS") || sql.contains("CHILDREN")
                || (!selected.equals("OUTSIDE") && sql.equals("SELECT CLOCK_TIMESTAMP()"));
    }

    /** equals·hashCode는 프록시 자체를 식별하고 나머지는 기존 JDBC 객체에 위임한다. */
    private static Object invoke(Object proxy, Object target, Method method, Object[] args) throws Throwable {
        if (method.getDeclaringClass() == Object.class) {
            if (method.getName().equals("equals")) {
                return proxy == args[0];
            }
            if (method.getName().equals("hashCode")) {
                return System.identityHashCode(proxy);
            }
        }
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException failure) {
            throw failure.getCause();
        }
    }

    record Counts(long business, long auth, long session, long other) {
        long dataStatements() {
            return business + auth + session;
        }

        long total() {
            return dataStatements() + other;
        }
    }

    private record Entry(String phase, String sql) { }
}
