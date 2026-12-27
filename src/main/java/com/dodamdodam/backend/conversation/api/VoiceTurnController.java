package com.dodamdodam.backend.conversation.api;

import com.dodamdodam.backend.auth.session.AuthenticatedSessionService;
import com.dodamdodam.backend.conversation.application.VoiceTurnSubmissionService;
import com.dodamdodam.backend.conversation.domain.TurnStatus;
import com.dodamdodam.backend.conversation.dto.StartConversationRequest;
import com.dodamdodam.backend.conversation.exception.ConversationException;
import com.dodamdodam.backend.conversation.exception.VoiceValidationException;
import com.dodamdodam.backend.conversation.infrastructure.VoiceAudioValidator;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.Part;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.InsufficientAuthenticationException;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.multipart.MultipartHttpServletRequest;
import org.springframework.web.util.WebUtils;

/** 아이의 multipart 발화 요청을 기존 접수 흐름에 전달한다. */
@RestController
class VoiceTurnController {

    private static final Logger LOG = LoggerFactory.getLogger(VoiceTurnController.class);
    private static final MediaType WEBM_AUDIO = MediaType.parseMediaType("audio/webm");
    private final AuthenticatedSessionService authentication;
    private final VoiceAudioValidator voice;
    private final VoiceTurnSubmissionService submissions;

    /** 로그인·음성 검증·접수 서비스를 연결한다. */
    VoiceTurnController(AuthenticatedSessionService authentication, VoiceAudioValidator voice, VoiceTurnSubmissionService submissions) {
        this.authentication = authentication;
        this.voice = voice;
        this.submissions = submissions;
    }

    /** 서버 로그인 세션과 원본 음성을 접수에 전달하고 응답 전 재검사할 정보를 기록한다. */
    @PostMapping(ConversationActionResponseFilter.TURN_PATH)
    ResponseEntity<Map<String, Accepted>> submit(HttpServletRequest request, @PathVariable String childId,
                                                  @PathVariable String conversationId) {
        var session = authentication.requireAuthenticatedSession(request);
        var servletSession = request.getSession(false);
        if (servletSession == null) {
            throw new InsufficientAuthenticationException("로그인이 필요합니다.");
        }
        var sessionId = servletSession.getId();
        var child = StartConversationRequest.parseChildId(childId);
        var conversation = StartConversationRequest.parseUuid(conversationId, "conversationId");
        if (!hasMediaType(request.getContentType(), MediaType.MULTIPART_FORM_DATA)) {
            throw ConversationException.audioUnsupported();
        }

        var parts = readParts(request);
        var keyPart = requirePart(parts, "clientRequestId", false);
        var audioPart = requirePart(parts, "audio", true);
        if (parts.size() != 2) {
            throw ConversationException.validation("body");
        }
        var key = readKey(keyPart);
        try {
            var audio = readAudio(audioPart);
            var result = submissions.submit(session, sessionId, child, conversation, key, audio, () -> {
                if (!hasMediaType(audioPart.getContentType(), WEBM_AUDIO)) {
                    throw ConversationException.audioUnsupported();
                }
                voice.validate(audio);
            });
            var turnId = result.turn().turnId();
            ConversationActionResponseFilter.protectTurn(request, session, child, conversation, key, turnId, result.newlyAccepted());
            return ResponseEntity.accepted().body(Map.of("data", accepted(child, conversation, key, turnId)));
        }
        catch (VoiceValidationException failure) {
            throw mapVoiceFailure(failure);
        }
    }

    /** 서블릿 파서를 한 번 사용해 파트 제한과 요청 종료 시 파일 정리를 적용한다. */
    private Collection<Part> readParts(HttpServletRequest request) {
        try {
            var multipart = WebUtils.getNativeRequest(request, MultipartHttpServletRequest.class);
            if (multipart != null) {
                // 지연 파싱의 용량 예외를 MVC의 표준 multipart 예외로 받는다.
                multipart.getMultiFileMap();
            }
            return request.getParts();
        }
        catch (MaxUploadSizeExceededException failure) {
            throw ConversationException.audioTooLarge();
        }
        catch (MultipartException | IOException | ServletException failure) {
            throw ConversationException.validation("body");
        }
    }

    /** 파트 이름의 중복과 텍스트·파일 종류의 혼용을 거부한다. */
    private Part requirePart(Collection<Part> parts, String name, boolean file) {
        var matches = parts.stream().filter(part -> part.getName().equals(name)).toList();
        if (matches.size() != 1 || (matches.getFirst().getSubmittedFileName() != null) != file) {
            throw ConversationException.validation(name);
        }
        return matches.getFirst();
    }

    /** 클라이언트 키는 완전한 UUID 문자열만 읽는다. */
    private UUID readKey(Part part) {
        try (var input = part.getInputStream()) {
            return StartConversationRequest.parseUuid(new String(input.readNBytes(37), StandardCharsets.US_ASCII), "clientRequestId");
        }
        catch (IOException failure) {
            throw ConversationException.validation("clientRequestId");
        }
    }

    /** 원본 음성만 읽고 멱등 키의 해시 입력과 디코더 입력에 같은 값을 사용한다. */
    private byte[] readAudio(Part part) {
        try (var input = part.getInputStream()) {
            return voice.readBounded(input);
        }
        catch (IOException failure) {
            throw ConversationException.validation("audio");
        }
    }

    /** MIME 파라미터는 허용하고 와일드카드와 다른 타입은 거부한다. */
    private boolean hasMediaType(String contentType, MediaType expected) {
        if (contentType == null) {
            return false;
        }
        try {
            var actual = MediaType.parseMediaType(contentType);
            return actual.equalsTypeAndSubtype(expected);
        }
        catch (IllegalArgumentException failure) {
            return false;
        }
    }

    /** 입력 오류를 공개 계약으로 변환하고 실행 환경 예외는 공통 처리기로 전달한다. */
    private RuntimeException mapVoiceFailure(VoiceValidationException failure) {
        return switch (failure.reason()) {
            case TOO_LARGE -> ConversationException.audioTooLarge();
            case TOO_LONG, INPUT_READ_FAILED -> ConversationException.validation("audio");
            case INVALID_AUDIO -> ConversationException.audioUnsupported();
            default -> {
                LOG.warn("발화 음성 검증 환경 장애 ({})", failure.reason());
                yield failure;
            }
        };
    }

    /** 폴링 API와 동일한 정규 경로를 신규·중복 접수에 사용한다. */
    static Accepted accepted(UUID childId, UUID conversationId, UUID key, UUID turnId) {
        var statusUrl = "/api/v1/children/%s/conversations/%s/turns/%s".formatted(childId, conversationId, turnId);
        return new Accepted(turnId, key, TurnStatus.PROCESSING, statusUrl);
    }

    record Accepted(UUID turnId, UUID clientRequestId, TurnStatus status, String statusUrl) { }
}
