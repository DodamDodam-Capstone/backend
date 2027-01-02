package com.dodamdodam.backend.conversation.api;

import com.dodamdodam.backend.auth.session.AuthenticatedSession;
import com.dodamdodam.backend.auth.session.AuthenticatedSessionService;
import com.dodamdodam.backend.child.application.ChildService;
import com.dodamdodam.backend.conversation.application.ConversationEndService;
import com.dodamdodam.backend.conversation.application.ConversationResumeService;
import com.dodamdodam.backend.conversation.application.ConversationService;
import com.dodamdodam.backend.conversation.dto.EndConversationResult;
import com.dodamdodam.backend.conversation.dto.EndConversationResult.EndPendingReceipt;
import com.dodamdodam.backend.conversation.dto.ResumeConversationResult;
import com.dodamdodam.backend.conversation.dto.StartConversationRequest;
import com.dodamdodam.backend.conversation.dto.StartConversationResult;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.InsufficientAuthenticationException;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/** 공통 접근 검증을 거친 대화 시작·이어하기·종료 요청을 각 서비스에 연결한다. */
@RestController
public class ConversationController {

    private final AuthenticatedSessionService authentication;
    private final ChildService children;
    private final ConversationService conversations;
    private final ConversationResumeService resumes;
    private final ConversationEndService ends;

    /** 기존 로그인·자녀 소유권 정책을 재사용한다. */
    public ConversationController(AuthenticatedSessionService authentication, ChildService children,
            ConversationService conversations, ConversationResumeService resumes, ConversationEndService ends) {
        this.authentication = authentication;
        this.children = children;
        this.conversations = conversations;
        this.resumes = resumes;
        this.ends = ends;
    }

    /** 신규 생성은 201과 Location, 같은 키 재전송은 기존 시작 정보만 200으로 반환한다. */
    @PostMapping("/api/v1/children/{childId}/conversations")
    public ResponseEntity<Map<String, StartConversationResult>> start(HttpServletRequest request,
            @PathVariable String childId, @RequestBody JsonNode body) {
        var prepared = prepareStart(request, childId, body);
        var outcome = conversations.create(prepared.session(), prepared.childId(), prepared.input(), requireSessionId(request));
        ConversationStartResponseFilter.protect(request, prepared.session(), prepared.childId(),
                prepared.input().clientRequestId(), outcome.result().conversationId());
        var bodyData = Map.of("data", outcome.result());
        if (!outcome.created()) {
            return ResponseEntity.ok(bodyData);
        }
        var location = URI.create("/api/v1/children/" + prepared.childId() + "/conversations/" + outcome.result().conversationId());
        return ResponseEntity.created(location).body(bodyData);
    }

    /** 본문 없이 현재 로그인 문맥에 대화를 연결하고 전송 직전 재검사할 대상을 남긴다. */
    @PostMapping(ConversationActionResponseFilter.RESUME_PATH)
    public Map<String, ResumeConversationResult> resume(HttpServletRequest request,
            @PathVariable String childId, @PathVariable String conversationId) {
        var action = prepareAction(request, childId, conversationId);
        var result = resumes.resume(action.session(), action.childId(), action.conversationId(), action.sessionId());
        ConversationActionResponseFilter.protect(request, action.session(), action.childId(), action.conversationId());
        return Map.of("data", result);
    }

    /** 기존 연결로 종료를 접수하거나 같은 경로로 종료 결과를 재확인한다. */
    @PostMapping(ConversationActionResponseFilter.END_PATH)
    public ResponseEntity<Map<String, EndConversationResult>> end(HttpServletRequest request,
            @PathVariable String childId, @PathVariable String conversationId) {
        var action = prepareAction(request, childId, conversationId);
        var result = ends.end(action.session(), action.childId(), action.conversationId(), action.sessionId());
        ConversationActionResponseFilter.protect(request, action.session(), action.childId(), action.conversationId());
        var body = Map.of("data", result);
        return result instanceof EndPendingReceipt ? ResponseEntity.accepted().body(body) : ResponseEntity.ok(body);
    }

    /** 잠금 대기 후에도 요청을 시작한 저장 세션을 대조하며 새 세션을 만들지 않는다. */
    private String requireSessionId(HttpServletRequest request) {
        var session = request.getSession(false);
        if (session == null) {
            throw new InsufficientAuthenticationException("로그인이 필요합니다.");
        }
        return session.getId();
    }

    /** 이어하기와 종료 모두 기존 로그인과 세션을 확인한 뒤 경로 식별자를 검증한다. */
    private PreparedAction prepareAction(HttpServletRequest request, String childId, String conversationId) {
        var current = authentication.requireAuthenticatedSession(request);
        var sessionId = requireSessionId(request);
        var child = StartConversationRequest.parseChildId(childId);
        var conversation = StartConversationRequest.parseUuid(conversationId, "conversationId");
        return new PreparedAction(current, child, conversation, sessionId);
    }

    /** 인증→구조→소유권 순서로 검증한 내부 입력을 준비하며 성공 응답이나 ID를 만들지 않는다. */
    public PreparedStart prepareStart(HttpServletRequest request, String childId, JsonNode body) {
        var current = authentication.requireAuthenticatedSession(request);
        var parsedChildId = StartConversationRequest.parseChildId(childId);
        var input = StartConversationRequest.fromJson(body);
        var child = children.requireChildAccess(current.accountId(), parsedChildId);
        // CSRF는 기존 Security 필터가 처리하며, 최종 시간·문맥 확인은 생성 트랜잭션에 남긴다.
        return new PreparedStart(current, child.childId(), input);
    }

    private record PreparedAction(AuthenticatedSession session, UUID childId, UUID conversationId, String sessionId) { }

    /** 생성 서비스에 전달할 내부 문맥이며 공개 API 응답으로 직렬화하지 않는다. */
    public record PreparedStart(AuthenticatedSession session, UUID childId, StartConversationRequest input) { }
}
