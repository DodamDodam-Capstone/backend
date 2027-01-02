package com.dodamdodam.backend.auth.session;

import jakarta.servlet.http.HttpServletRequest;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.springframework.core.convert.ConversionException;
import org.springframework.dao.DataAccessException;
import org.springframework.security.authentication.AuthenticationTrustResolverImpl;
import org.springframework.security.authentication.InsufficientAuthenticationException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.session.Session;
import org.springframework.session.jdbc.JdbcIndexedSessionRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
public class AuthenticatedSessionService {

    public static final String ACCOUNT_ID = "accountId";
    public static final String SECURITY_CONTEXT_ID = "securityContextId";
    static final String COOKIE_RENEWAL = AuthenticatedSessionService.class.getName() + ".cookieRenewal";

    private final SessionSecurityRepository repository;
    private final JdbcIndexedSessionRepository sessions;
    private final TransactionalStoredSessionLookup transactionalSessions;
    private final AuthenticationTrustResolverImpl trustResolver = new AuthenticationTrustResolverImpl();

    /** 업무 문맥과 실제 JDBC 세션을 함께 검증할 저장소를 연결한다. */
    public AuthenticatedSessionService(SessionSecurityRepository repository, JdbcIndexedSessionRepository sessions,
            TransactionalStoredSessionLookup transactionalSessions) {
        this.repository = repository;
        this.sessions = sessions;
        this.transactionalSessions = transactionalSessions;
    }

    /** 실제 세션과 업무 문맥을 확인하고 저장소 장애를 인증 무효와 구분한다. */
    public AuthenticatedSession requireAuthenticatedSession(HttpServletRequest request) {
        try {
            var session = request.getSession(false);
            if (session == null) {
                throw new InsufficientAuthenticationException("로그인이 필요합니다.");
            }
            var authenticated = validate(SecurityContextHolder.getContext().getAuthentication(),
                    session.getAttribute(ACCOUNT_ID), session.getAttribute(SECURITY_CONTEXT_ID),
                    session.getAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY)).context();
            markCookieRenewal(request, session.getId(), authenticated);
            return authenticated;
        }
        catch (DataAccessException | TransactionException | ConversionException failure) {
            throw new AuthStateUnavailableException(failure);
        }
    }

    /** 저장 세션을 재대조하며 업무 Tx 안에서는 추가 커넥션·물리 삭제 없이 검증한다. */
    public Session requireCurrentStoredSession(String sessionId, AuthenticatedSession expected) {
        return validateCurrentStoredSession(sessionId, expected).stored();
    }

    /** 기존 업무 잠금을 모두 획득한 Tx에서 저장 세션을 잠근 뒤 기존 인증 검사를 적용한다. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Session requireCurrentStoredSessionWithKeyShare(String sessionId, AuthenticatedSession expected) {
        try {
            if (!transactionalSessions.lockForKeyShare(sessionId)) {
                throw new InsufficientAuthenticationException("로그인이 필요합니다.");
            }
        }
        catch (DataAccessException | TransactionException failure) {
            throw new AuthStateUnavailableException(failure);
        }
        return requireCurrentStoredSession(sessionId, expected);
    }

    /** 기존 업무 Tx에서 저장 세션 조회 후 문맥을 검증한 DB 시각을 반환하며 새 Tx·커넥션을 열지 않는다. */
    @Transactional(propagation = Propagation.MANDATORY)
    public OffsetDateTime requireCurrentStoredSessionCheckedAt(String sessionId, AuthenticatedSession expected) {
        return validateCurrentStoredSession(sessionId, expected).checkedAt();
    }

    /** 기존 저장소 선택·만료·검사 순서를 공유하며 이번 검사의 시각만 결과에 함께 보관한다. */
    private StoredValidation validateCurrentStoredSession(String sessionId, AuthenticatedSession expected) {
        try {
            Session stored = TransactionSynchronizationManager.isActualTransactionActive()
                    ? transactionalSessions.findById(sessionId) : sessions.findById(sessionId);
            // 조회 이후에도 만료된 세션을 인증 문맥 검증에 사용하지 않는다.
            if (stored != null && stored.isExpired()) {
                throw new InsufficientAuthenticationException("로그인이 필요합니다.");
            }
            var checkedAt = validateStoredSession(stored, expected);
            return new StoredValidation(stored, checkedAt);
        }
        catch (DataAccessException | TransactionException | ConversionException failure) {
            throw new AuthStateUnavailableException(failure);
        }
    }

    /** 저장된 세션을 다시 검증하며 인증 저장소 확인 실패를 명시적으로 전달한다. */
    void requireStoredSession(Session stored, AuthenticatedSession expected) {
        validateStoredSession(stored, expected);
    }

    /** 저장 정보의 인증 판정 뒤 기대 문맥을 대조하는 기존 우선순위를 유지한다. */
    private OffsetDateTime validateStoredSession(Session stored, AuthenticatedSession expected) {
        try {
            if (stored == null) {
                throw new InsufficientAuthenticationException("로그인이 필요합니다.");
            }
            Object context = stored.getAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY);
            var authentication = context instanceof SecurityContext security ? security.getAuthentication() : null;
            var actual = validate(authentication, stored.getAttribute(ACCOUNT_ID), stored.getAttribute(SECURITY_CONTEXT_ID), context);
            if (!expected.equals(actual.context())) {
                throw new InsufficientAuthenticationException("로그인이 필요합니다.");
            }
            return actual.checkedAt();
        }
        catch (DataAccessException | TransactionException | ConversionException failure) {
            throw new AuthStateUnavailableException(failure);
        }
    }

    // 현재 요청에 쿠키 갱신용 정보를 남깁니다.
    static void markCookieRenewal(HttpServletRequest request, String sessionId, AuthenticatedSession context) {
        request.setAttribute(COOKIE_RENEWAL, new CookieRenewal(sessionId, context));
    }

    //다음 조건을 모두 만족해야 인증을 허용합니다.
    // - 현재 인증 정보가 유효함
    // - 계정 ID와 문맥 ID가 실제 UUID 타입임
    // - 현재 principal 이름이 계정 UUID와 같음
    // - 세션에도 유효한 SecurityContext가 저장되어 있음
    // - 저장된 principal도 같은 계정을 가리킴
    // - DB의 해당 문맥이 현재 유효함
    // 하나라도 실패하면 인증 예외를 던지고, 모두 통과하면 AuthenticatedSession을 만듭니다.
    /** 전달받은 인증·세션 저장 정보·DB 문맥을 대조하고 하나라도 불일치하면 인증을 거부한다. */
    private ValidatedContext validate(Authentication authentication, Object account, Object context, Object security) {
        // 전달받은 인증 정보가 익명이 아닌 인증 완료 상태인지 확인한다.
        if (!trustResolver.isAuthenticated(authentication)
                // 세션의 계정 ID가 누락되지 않은 UUID인지 확인한다.
                || !(account instanceof UUID accountId)
                // 세션의 로그인 문맥 ID가 누락되지 않은 UUID인지 확인한다.
                || !(context instanceof UUID contextId)
                // 전달받은 principal이 세션의 계정 ID와 같은지 확인한다.
                || !accountId.toString().equals(authentication.getName())
                // 세션의 보안 정보가 SecurityContext 타입으로 저장되어 있는지 확인한다.
                || !(security instanceof SecurityContext storedContext)
                // 저장된 인증 정보도 익명이 아닌 인증 완료 상태인지 확인한다.
                || !trustResolver.isAuthenticated(storedContext.getAuthentication())
                // 저장된 principal도 같은 계정을 가리키는지 확인한다.
                || !accountId.toString().equals(storedContext.getAuthentication().getName())) {
            // 어느 조건이든 실패하면 이 요청의 인증을 거부한다.
            throw new InsufficientAuthenticationException("로그인이 필요합니다.");
        }
        // 실제 저장 세션 조회 이후의 문맥 상태·시각을 한 SQL로 읽고 기존 판정 규칙을 적용한다.
        var validity = repository.findCurrentContextValidity(accountId, contextId)
                .filter(SessionSecurityRepository.SessionValidity::isValid)
                .orElseThrow(() -> new InsufficientAuthenticationException("로그인이 필요합니다."));
        return new ValidatedContext(new AuthenticatedSession(accountId, contextId), validity.checkedAt());
    }

    private record ValidatedContext(AuthenticatedSession context, OffsetDateTime checkedAt) { }

    private record StoredValidation(Session stored, OffsetDateTime checkedAt) { }

    record CookieRenewal(String sessionId, AuthenticatedSession context) { }
}
