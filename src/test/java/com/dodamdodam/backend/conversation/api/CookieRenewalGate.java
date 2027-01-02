package com.dodamdodam.backend.conversation.api;

import com.dodamdodam.backend.auth.session.SessionCookieRenewalFilter;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.springframework.session.Session;
import org.springframework.session.jdbc.JdbcIndexedSessionRepository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doAnswer;

public final class CookieRenewalGate {

    public static HttpResponse<String> send(JdbcIndexedSessionRepository sessions, String sessionId,
                                            HttpRequest request, Consumer<HttpClient> duringRenewal) throws Exception {
        Session persistent = sessions.findById(sessionId);
        persistent.setMaxInactiveInterval(Duration.ofSeconds(-1));
        var ready = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        doAnswer(invocation -> {
            var stored = invocation.callRealMethod();
            // 같은 세션의 앞선 인증 조회는 통과시키고 쿠키 갱신용 조회만 반환 직전에 멈춘다.
            boolean renewing = StackWalker.getInstance().walk(frames -> frames.anyMatch(frame ->
                    frame.getClassName().equals(SessionCookieRenewalFilter.class.getName())
                            && frame.getMethodName().equals("renew")));
            if (renewing) {
                ready.countDown();
                assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
            }
            return stored;
        }).when(sessions).findById(sessionId);

        try (var client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()) {
            var pending = client.sendAsync(request, HttpResponse.BodyHandlers.ofString());
            pending.whenComplete((_, _) -> ready.countDown());
            try {
                assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
                if (pending.isDone()) {
                    throw new AssertionError("쿠키 갱신 대기 전 응답 상태 " + pending.get().statusCode());
                }
                duringRenewal.accept(client);
                assertThat(pending).isNotDone();
            } finally {
                release.countDown();
            }
            return pending.get(15, TimeUnit.SECONDS);
        }
    }
}
