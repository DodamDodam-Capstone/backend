package com.dodamdodam.backend.conversation.application;

import com.dodamdodam.backend.auth.session.AuthenticatedSession;
import com.dodamdodam.backend.auth.session.AuthenticatedSessionService;
import com.dodamdodam.backend.auth.session.SessionSecurityRepository;
import com.dodamdodam.backend.child.application.ChildService;
import com.dodamdodam.backend.child.exception.ChildException;
import com.dodamdodam.backend.conversation.domain.ConversationServiceHours;
import com.dodamdodam.backend.conversation.domain.TurnStatus;
import com.dodamdodam.backend.conversation.dto.TurnView;
import com.dodamdodam.backend.conversation.exception.ConversationException;
import com.dodamdodam.backend.conversation.infrastructure.ConversationRepository;
import com.dodamdodam.backend.conversation.infrastructure.ConversationClosureRepository;
import com.dodamdodam.backend.conversation.infrastructure.ConversationRepository.StoredConversation;
import com.dodamdodam.backend.conversation.infrastructure.ConversationTurnRepository;
import com.dodamdodam.backend.conversation.infrastructure.ConversationTurnRepository.StoredTurn;
import com.dodamdodam.backend.conversation.infrastructure.TurnProcessingProperties;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@EnableConfigurationProperties(TurnProcessingProperties.class)
public class TurnAcceptanceService {

    private final SessionSecurityRepository security;
    private final AuthenticatedSessionService authentication;
    private final ChildService children;
    private final ConversationRepository conversations;
    private final ConversationTurnRepository turns;
    private final ConversationClosureRepository closure;
    private final TurnProcessingProperties properties;
    private final ConversationAccessTransaction transaction;

    /** 공통 접근·DB 시각과 발화 저장소를 하나의 짧은 접수 트랜잭션에 연결한다. */
    public TurnAcceptanceService(SessionSecurityRepository security, AuthenticatedSessionService authentication,
            ChildService children, ConversationRepository conversations, ConversationTurnRepository turns,
            ConversationClosureRepository closure, TurnProcessingProperties properties, ConversationAccessTransaction transaction) {
        this.security = security;
        this.authentication = authentication;
        this.children = children;
        this.conversations = conversations;
        this.turns = turns;
        this.closure = closure;
        this.properties = properties;
        this.transaction = transaction;
    }

    /** 검증된 서버 로그인 문맥과 원본 audio 바이트를 받으며 신규 실행 자격은 접수 커밋 이후에만 반환한다. */
    @Transactional(propagation = Propagation.NEVER)
    public Acceptance accept(AuthenticatedSession session, UUID childId, UUID conversationId, UUID clientRequestId, byte[] originalAudio) {
        return acceptWithAudioCheck(session, null, childId, conversationId, clientRequestId, originalAudio, null);
    }

    /** HTTP 저장 세션을 받으며 기존 키 선확인 뒤 신규 음성만 트랜잭션 밖에서 검증한다. */
    @Transactional(propagation = Propagation.NEVER)
    public Acceptance accept(AuthenticatedSession session, String sessionId, UUID childId, UUID conversationId, UUID clientRequestId,
                             byte[] originalAudio, Runnable validateNewAudio) {
        return acceptWithAudioCheck(session, Objects.requireNonNull(sessionId, "서버 저장 세션 식별자가 필요합니다."),
                childId, conversationId, clientRequestId, originalAudio,
                Objects.requireNonNull(validateNewAudio));
    }

    /** 같은 해시로 신규 여부를 재검사하고 커밋 완료 이후에만 최초 실행 자격을 발급한다. */
    private Acceptance acceptWithAudioCheck(AuthenticatedSession session, @Nullable String sessionId, UUID childId,
                                            UUID conversationId, UUID clientRequestId, byte[] originalAudio,
                                            @Nullable Runnable validateNewAudio) {
        Objects.requireNonNull(session, "서버 로그인 문맥이 필요합니다.");
        Objects.requireNonNull(childId, "아이 식별자가 필요합니다.");
        Objects.requireNonNull(conversationId, "대화 식별자가 필요합니다.");
        Objects.requireNonNull(clientRequestId, "발화 요청 키가 필요합니다.");
        // 파일 처리·해시는 업무 잠금 전에 끝내며 메타데이터나 재인코딩 결과를 입력에 섞지 않는다.
        var hash = audioHash(Objects.requireNonNull(originalAudio, "원본 음성 바이트가 필요합니다."));
        if (validateNewAudio != null) {
            var previous = Objects.requireNonNull(transaction.execute(session, sessionId, childId, _ -> {
                var conversation = lockAcceptingConversation(session, sessionId, childId, conversationId);
                return findExistingOrCheckNew(session, sessionId, conversation, clientRequestId, hash);
            }));
            if (previous.isPresent()) {
                var stored = previous.orElseThrow();
                return new Acceptance(stored.view(), stored.processingDeadlineAt(), Optional.empty());
            }
            validateNewAudio.run();
        }
        var decision = Objects.requireNonNull(transaction.execute(session, sessionId, childId,
                _ -> acceptInTransaction(session, sessionId, childId, conversationId, clientRequestId, hash)));
        // 커밋 성공 후에만 최초 실행자에게 외부 입력으로 만들 수 없는 결과 저장 문맥을 발급한다.
        var permit = decision.created()
                ? Optional.of(new AcceptedTurn(session.accountId(), session.securityContextId(), childId, conversationId,
                        decision.stored().view().turnId()))
                : Optional.<AcceptedTurn>empty();
        return new Acceptance(decision.stored().view(), decision.stored().processingDeadlineAt(), permit);
    }

    /** 상위 잠금과 기존 키 검사 뒤 신규 HTTP 접수의 저장 세션을 다시 검증한다. */
    private AcceptanceDecision acceptInTransaction(AuthenticatedSession session, @Nullable String sessionId, UUID childId,
                                                   UUID conversationId, UUID clientRequestId, String hash) {
        var conversation = lockAcceptingConversation(session, sessionId, childId, conversationId);
        var existing = findExistingOrCheckNew(session, sessionId, conversation, clientRequestId, hash);
        if (existing.isPresent()) {
            return new AcceptanceDecision(existing.orElseThrow(), false);
        }

        int sequence = turns.nextSequence(conversationId);
        requireStoredSessionIfHttp(session, sessionId);
        // 순번 조회 이후 DB 시각으로 최초 기한을 확정하고 재전송에서는 다시 계산하지 않는다.
        var createdAt = conversations.currentTime();
        requireAccepting(conversation, createdAt);
        var stored = turns.insertProcessing(UUID.randomUUID(), conversationId, clientRequestId, hash, sequence,
                createdAt, createdAt.plus(properties.processingTimeout()));
        security.requireCurrentContextForUpdate(session.accountId(), session.securityContextId());
        // 기존 업무 행을 모두 잠근 뒤 저장 세션의 삭제와 접수 커밋 순서를 확정한다.
        if (sessionId != null) {
            authentication.requireCurrentStoredSessionWithKeyShare(sessionId, session);
        }
        requireAccepting(conversation, conversations.currentTime());
        return new AcceptanceDecision(stored, true);
    }

    /** HTTP 접수의 업무 판정과 INSERT 전에 현재 저장 세션과 기대 문맥을 대조한다. */
    private void requireStoredSessionIfHttp(AuthenticatedSession session, @Nullable String sessionId) {
        if (sessionId != null) {
            authentication.requireCurrentStoredSession(sessionId, session);
        }
    }

    /** 소유 대화 잠금 대기 뒤 저장 세션을 확인하고 현재 상태와 이용시간을 판정한다. */
    private StoredConversation lockAcceptingConversation(AuthenticatedSession session, @Nullable String sessionId,
                                                        UUID childId, UUID conversationId) {
        var conversation = lockOwnedConversation(session, sessionId, childId, conversationId);
        requireAccepting(conversation, conversations.currentTime());
        return conversation;
    }

    /** 로그인 문맥, 소유 아이, 대화 순서로 잠그고 조회 결과를 사용하기 전에 저장 세션을 확인한다. */
    private StoredConversation lockOwnedConversation(AuthenticatedSession session, @Nullable String sessionId,
                                                     UUID childId, UUID conversationId) {
        security.requireCurrentContextForUpdate(session.accountId(), session.securityContextId());
        children.requireChildAccessForUpdate(session.accountId(), childId,
                () -> requireStoredSessionIfHttp(session, sessionId));
        var conversation = conversations.findForUpdate(childId, conversationId);
        security.requireCurrentContextForUpdate(session.accountId(), session.securityContextId());
        requireStoredSessionIfHttp(session, sessionId);
        return conversation.orElseThrow(ChildException::notFound);
    }

    /** 기존 요청과 신규 충돌을 같은 규칙으로 확인하며 접근이 유효한 뒤에만 판정한다. */
    private Optional<StoredTurn> findExistingOrCheckNew(AuthenticatedSession session, @Nullable String sessionId, StoredConversation conversation,
                                                       UUID clientRequestId, String hash) {
        var conversationId = conversation.conversationId();
        // 발화→연결 순서로 잠그되, 아직 기존 결과를 반환하거나 해시 충돌을 공개하지 않는다.
        var existing = turns.findRequestForUpdate(conversationId, clientRequestId);
        boolean processing = existing.isEmpty() && turns.hasProcessingForUpdate(conversationId);
        boolean linked = conversations.hasLinkForUpdate(session.securityContextId(), conversationId);
        security.requireCurrentContextForUpdate(session.accountId(), session.securityContextId());
        // 발화·연결 잠금 대기 중 만료된 저장 세션은 이용시간과 업무 상태보다 먼저 판정한다.
        requireStoredSessionIfHttp(session, sessionId);
        var checkedAt = conversations.currentTime();
        requireAccepting(conversation, checkedAt);
        if (!linked) {
            throw ConversationException.childSessionRequired();
        }
        if (existing.isPresent()) {
            var stored = existing.orElseThrow();
            if (!stored.requestHash().equals(hash)) {
                throw ConversationException.idempotencyConflict();
            }
            // HTTP 응답 검증은 쿠키 갱신 중 로그아웃으로 생략될 수 있어 이미 확인한 만료는 여기서 확정한다.
            if (sessionId != null && expireIfDue(conversationId, stored, checkedAt)) {
                return Optional.of(turns.findForUpdate(conversationId, stored.view().turnId())
                        .orElseThrow(ConversationException::notFound));
            }
            return existing;
        }
        if (processing) {
            throw ConversationException.turnInProgress();
        }

        return Optional.empty();
    }

    /** 전송이 거절돼도 이미 확인한 만료가 취소되지 않도록 갱신을 커밋한 뒤 접근 권한을 다시 확인한다. */
    @Transactional(propagation = Propagation.NEVER)
    public TurnView verifyResponse(AuthenticatedSession session, String sessionId, UUID childId, UUID conversationId,
                                   UUID turnId) {
        var response = Objects.requireNonNull(transaction.execute(session, sessionId, childId, _ ->
                checkResponse(session, sessionId, childId, conversationId, turnId, false)));
        if (response.isPresent()) {
            return response.orElseThrow();
        }
        return Objects.requireNonNull(transaction.execute(session, sessionId, childId, _ ->
                checkResponse(session, sessionId, childId, conversationId, turnId, true))).orElseThrow();
    }

    /** 원래 발화와 현재 연결을 잠그고, 만료를 갱신한 경우에만 응답 판정을 다음 트랜잭션으로 넘긴다. */
    private Optional<TurnView> checkResponse(AuthenticatedSession session, String sessionId, UUID childId,
                                             UUID conversationId, UUID turnId, boolean afterExpiration) {
        var conversation = lockAcceptingConversation(session, sessionId, childId, conversationId);
        var turn = turns.findForUpdate(conversationId, turnId);
        boolean linked = turn.isPresent() && conversations.hasLinkForUpdate(session.securityContextId(), conversationId);
        // 접수와 응답 검증 중 어느 쪽에서 만료를 커밋했든 저장 세션 삭제와 최종 확인을 직렬화한다.
        if (afterExpiration || turn.filter(row -> "AI_TIMEOUT".equals(row.view().errorCode())).isPresent()) {
            authentication.requireCurrentStoredSessionWithKeyShare(sessionId, session);
        } else {
            authentication.requireCurrentStoredSession(sessionId, session);
        }
        var stored = turn.orElseThrow(ConversationException::notFound);
        var checkedAt = conversations.currentTime();
        requireAccepting(conversation, checkedAt);
        if (!linked) {
            throw ConversationException.childSessionRequired();
        }
        if (afterExpiration && stored.view().status() == TurnStatus.PROCESSING) {
            throw new IllegalStateException("만료를 확정한 발화가 아직 처리 중입니다.");
        }
        return expireIfDue(conversationId, stored, checkedAt) ? Optional.empty() : Optional.of(stored.view());
    }

    /** 대화와 원래 발화를 잠근 상태에서 최초 기한에 도달한 발화 한 건만 만료시킨다. */
    private boolean expireIfDue(UUID conversationId, StoredTurn stored, OffsetDateTime checkedAt) {
        if (stored.view().status() != TurnStatus.PROCESSING || checkedAt.isBefore(stored.processingDeadlineAt())) {
            return false;
        }
        if (closure.expireProcessing(conversationId, checkedAt) != 1) {
            throw new IllegalStateException("잠근 발화의 만료를 확정할 수 없습니다.");
        }
        return true;
    }

    /** 아이 내용 경로의 ENDED→이용시간→CLOSING/날짜 경계 우선순위를 유지한다. */
    private void requireAccepting(StoredConversation conversation, OffsetDateTime checkedAt) {
        if ("ENDED".equals(conversation.status())) {
            throw ConversationException.ended();
        }
        if (!checkedAt.isBefore(conversation.scheduledEndAt())) {
            var rejection = ConversationServiceHours.isOpen(checkedAt)
                    ? ConversationException.closing() : ConversationException.serviceHoursClosed();
            throw new ConversationAccessTransaction.MidnightReached(conversation.conversationId(), rejection);
        }
        var window = ConversationServiceHours.requireOpen(checkedAt);
        if (!"ACTIVE".equals(conversation.status()) || !window.serviceDate().equals(conversation.serviceDate())) {
            throw ConversationException.closing();
        }
    }

    /** 수신한 audio 파트의 실제 바이트만 표준 SHA-256 소문자 hex64로 변환한다. */
    private String audioHash(byte[] originalAudio) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(originalAudio));
        }
        catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException("표준 SHA-256을 사용할 수 없습니다.", failure);
        }
    }

    /** HTTP 응답이 아닌 내부 결과이며 재전송에는 결과 저장 문맥을 새로 발급하지 않는다. */
    public static final class Acceptance {
        private final TurnView turn;
        private final OffsetDateTime processingDeadlineAt;
        private final Optional<AcceptedTurn> completionPermit;

        /** 접수 커밋 이후 서비스 내부에서만 생성한다. */
        private Acceptance(TurnView turn, OffsetDateTime processingDeadlineAt, Optional<AcceptedTurn> completionPermit) {
            this.turn = turn;
            this.processingDeadlineAt = processingDeadlineAt;
            this.completionPermit = completionPermit;
        }

        /** 접근 검사를 통과한 접수 시점의 공개 발화 정보다. */
        public TurnView turn() { return turn; }

        /** 재전송으로 갱신하지 않는 DB의 원래 기한이다. */
        public OffsetDateTime processingDeadlineAt() { return processingDeadlineAt; }

        /** 최초 커밋 실행자의 1회 AI 시도 자격이며 재시작 복구권이 아니다. */
        public boolean newlyAccepted() { return completionPermit.isPresent(); }

        /** 최초 실행자의 후속 결과 저장에만 전달하며 HTTP 입력·응답으로 사용하지 않는다. */
        public Optional<AcceptedTurn> completionPermit() { return completionPermit; }
    }

    /** 검증된 최초 접수에 묶인 내부 문맥이다. 외부 호출자는 ID를 조합해 생성할 수 없다. */
    public static final class AcceptedTurn {
        private final UUID accountId;
        private final UUID securityContextId;
        private final UUID childId;
        private final UUID conversationId;
        private final UUID turnId;

        /** 최초 접수 서비스만 생성하며 원본 음성·해시·텍스트를 보관하지 않는다. */
        private AcceptedTurn(UUID accountId, UUID securityContextId, UUID childId, UUID conversationId, UUID turnId) {
            this.accountId = accountId;
            this.securityContextId = securityContextId;
            this.childId = childId;
            this.conversationId = conversationId;
            this.turnId = turnId;
        }

        /** 결과 저장의 최상위 잠금 대상이다. */
        UUID accountId() { return accountId; }

        /** 현재 로그인 검증과 구분하는 최초 접수 문맥이다. */
        UUID securityContextId() { return securityContextId; }

        /** 최초 접수에서 소유권을 확인한 아이다. */
        UUID childId() { return childId; }

        /** 결과를 다른 대화에 섞지 않기 위한 원래 대상이다. */
        UUID conversationId() { return conversationId; }

        /** 최초 커밋한 PROCESSING 발화만 식별한다. */
        UUID turnId() { return turnId; }

        /** 내부 ID나 내용을 진단 문자열로 노출하지 않는다. */
        @Override
        public String toString() { return "AcceptedTurn[internal]"; }
    }

    /** 커밋 전 판정은 외부로 반환하거나 실행 자격으로 사용하지 않는다. */
    private record AcceptanceDecision(StoredTurn stored, boolean created) { }
}
