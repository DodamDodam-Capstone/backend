package com.dodamdodam.backend.conversation.api;

import com.dodamdodam.backend.auth.session.AuthenticatedSessionService;
import com.dodamdodam.backend.conversation.application.VoiceTurnSubmissionService;
import com.dodamdodam.backend.conversation.domain.TurnStatus;
import com.dodamdodam.backend.conversation.dto.StartConversationRequest;
import com.dodamdodam.backend.conversation.exception.ConversationException;
import com.dodamdodam.backend.conversation.exception.VoiceValidationException;
import com.dodamdodam.backend.conversation.infrastructure.VoiceAudioValidator;
import jakarta.servlet.MultipartConfigElement;
import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.Part;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.Map;
import java.util.UUID;
import org.apache.tomcat.util.http.fileupload.impl.FileCountLimitExceededException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.InsufficientAuthenticationException;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.multipart.MultipartHttpServletRequest;
import org.springframework.web.util.WebUtils;

import static com.dodamdodam.backend.conversation.exception.VoiceValidationException.Reason.INPUT_READ_FAILED;
import static com.dodamdodam.backend.conversation.exception.VoiceValidationException.Reason.TEMP_STORAGE_FAILED;

/** 아이의 multipart 발화 요청을 기존 접수 흐름에 전달한다. */
@RestController
class VoiceTurnController {

    private static final Logger LOG = LoggerFactory.getLogger(VoiceTurnController.class);
    private static final MediaType WEBM_AUDIO = MediaType.parseMediaType("audio/webm");
    private final AuthenticatedSessionService authentication;
    private final VoiceAudioValidator voice;
    private final VoiceTurnSubmissionService submissions;
    private final VoiceMultipartRequestLimit requestLimit;
    private final String multipartLocation;

    /** 로그인·음성 접수를 연결하고 서블릿의 실제 multipart 저장 위치 설정을 받는다. */
    VoiceTurnController(AuthenticatedSessionService authentication, VoiceAudioValidator voice, VoiceTurnSubmissionService submissions,
                        VoiceMultipartRequestLimit requestLimit, ObjectProvider<MultipartConfigElement> multipartConfig) {
        this.authentication = authentication;
        this.voice = voice;
        this.submissions = submissions;
        this.requestLimit = requestLimit;
        var config = multipartConfig.getIfAvailable();
        this.multipartLocation = config == null ? "" : config.getLocation();
    }

    /** 전송 헤더 검사를 통과한 요청에서 로그인 확인 뒤 원본 음성을 읽고 접수한다. */
    @PostMapping(value = ConversationActionResponseFilter.TURN_PATH, produces = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Map<String, Accepted>> submit(HttpServletRequest request, @RequestHeader HttpHeaders headers,
                                                  @PathVariable String childId, @PathVariable String conversationId) {
        if (!acceptsJson(headers)) {
            return ResponseEntity.status(HttpStatus.NOT_ACCEPTABLE).build();
        }
        var session = authentication.requireAuthenticatedSession(request);
        var servletSession = request.getSession(false);
        if (servletSession == null) {
            throw new InsufficientAuthenticationException("로그인이 필요합니다.");
        }
        var sessionId = servletSession.getId();
        var child = StartConversationRequest.parseChildId(childId);
        var conversation = StartConversationRequest.parseUuid(conversationId, "conversationId");

        try {
            var parts = readParts(request);
            var keyPart = requirePart(parts, "clientRequestId", false);
            var audioPart = requirePart(parts, "audio", true);
            if (parts.size() != 2) {
                throw ConversationException.validation("body");
            }
            var key = readKey(keyPart);
            var audio = readAudio(audioPart);
            var result = submissions.submit(session, sessionId, child, conversation, key, audio, () -> {
                // 신규 음성은 서블릿이 노출한 Content-Type 값이 하나일 때만 검증한다.
                var types = audioPart.getHeaders(HttpHeaders.CONTENT_TYPE);
                if (types.size() != 1 || !hasMediaType(types.iterator().next(), WEBM_AUDIO)) {
                    throw ConversationException.audioUnsupported();
                }
                voice.validate(audio);
            });
            var turnId = result.turn().turnId();
            ConversationActionResponseFilter.protectTurn(request, session, child, conversation, key, turnId, result.newlyAccepted());
            return ResponseEntity.accepted().contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("data", accepted(child, conversation, key, turnId)));
        }
        catch (VoiceValidationException failure) {
            throw mapVoiceFailure(failure);
        }
    }

    /** 접수 전에 최종 UTF-8 JSON 응답과 가장 구체적으로 일치하는 범위의 허용 여부를 확인한다. */
    private boolean acceptsJson(HttpHeaders headers) {
        var accepted = headers.getAccept();
        return accepted.isEmpty() || accepted.stream()
                .filter(type -> type.isCompatibleWith(MediaType.APPLICATION_JSON))
                .filter(type -> type.getCharset() == null || StandardCharsets.UTF_8.equals(type.getCharset()))
                .max(Comparator.comparing(MediaType::isConcrete)
                        .thenComparing(type -> !type.isWildcardType())
                        .thenComparing(type -> type.getCharset() != null)
                        .thenComparingDouble(MediaType::getQualityValue))
                .map(type -> type.getQualityValue() > 0)
                .orElse(false);
    }

    /** 지연 파싱 실패로 남은 파트를 정리한 뒤 구조·크기·임시 저장 오류를 구분한다. */
    private Collection<Part> readParts(HttpServletRequest request) {
        try (var counter = requestLimit.observeParts(request)) {
            var multipart = WebUtils.getNativeRequest(request, MultipartHttpServletRequest.class);
            if (multipart != null) {
                try {
                    multipart.getMultiFileMap();
                }
                catch (MultipartException failure) {
                    // Spring이 헤더 파싱을 끝내지 못하면 MVC의 파트 정리가 생략된다.
                    deleteCachedPartsAfterParseFailure(request);
                    throw failure;
                }
            }
            var parts = request.getParts();
            requestLimit.verifyRemainingBody(request);
            if (!counter.matches(parts.size())) {
                throw ConversationException.validation("body");
            }
            return parts;
        }
        catch (MaxUploadSizeExceededException failure) {
            // Spring은 Tomcat의 파트 개수 제한도 같은 용량 예외로 감싼다.
            if (failure.contains(FileCountLimitExceededException.class)) {
                throw ConversationException.validation("body");
            }
            throw ConversationException.audioTooLarge();
        }
        catch (MultipartException | IOException | ServletException failure) {
            if (multipartStorageFailed(request, failure)) {
                throw new VoiceValidationException(TEMP_STORAGE_FAILED);
            }
            throw ConversationException.validation("body");
        }
    }

    /** 지연 파싱을 시도한 요청에서만 Tomcat의 캐시된 파트를 슬롯 반환 전에 정리한다. */
    private void deleteCachedPartsAfterParseFailure(HttpServletRequest request) {
        Collection<Part> parts;
        try {
            parts = request.getParts();
        }
        catch (IOException | ServletException | RuntimeException failure) {
            // 서블릿 파서도 실패했다면 캐시된 예외가 다시 전달되며 최초 오류를 유지한다.
            return;
        }
        for (var part : parts) {
            try {
                part.delete();
            }
            catch (IOException | RuntimeException failure) {
                // 한 파트의 실패에도 나머지를 정리하며 경로나 원본을 기록하지 않는다.
                LOG.warn("파싱에 실패한 음성 요청의 임시 파트를 삭제하지 못했습니다.");
            }
        }
    }

    /** 파서의 원인과 서블릿이 실제로 사용하는 디렉터리의 상태로 저장소 장애를 확인한다. */
    private boolean multipartStorageFailed(HttpServletRequest request, Exception failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof FileSystemException || cause instanceof FileNotFoundException) {
                return true;
            }
            // Tomcat에서 파일 쓰기가 실패하면 일반 IOException도 올 수 있어 실제 파일 출력 프레임을 확인한다.
            if (cause instanceof IOException && Arrays.stream(cause.getStackTrace())
                    .anyMatch(frame -> FileOutputStream.class.getName().equals(frame.getClassName()))) {
                return true;
            }
        }
        var directory = new File(multipartLocation);
        if (!directory.isAbsolute()) {
            if (!(request.getServletContext().getAttribute(ServletContext.TEMPDIR) instanceof File containerTemp)) {
                return false;
            }
            directory = multipartLocation.isEmpty() ? containerTemp : new File(containerTemp, multipartLocation);
        }
        return !directory.isDirectory() || !Files.isWritable(directory.toPath());
    }

    /** 중복 파트와 종류를 확인한 뒤 원본 헤더의 문법·선언 횟수와 파싱된 타입·필드명을 대조한다. */
    private Part requirePart(Collection<Part> parts, String name, boolean file) {
        var matches = parts.stream().filter(part -> part.getName().equals(name)).toList();
        if (matches.size() != 1 || (matches.getFirst().getSubmittedFileName() != null) != file) {
            throw ConversationException.validation(name);
        }
        var part = matches.getFirst();
        if (part.getHeaders(HttpHeaders.CONTENT_DISPOSITION).size() > 1) {
            throw ConversationException.validation(name);
        }
        var raw = part.getHeader(HttpHeaders.CONTENT_DISPOSITION);
        if (raw == null) {
            throw ConversationException.validation("body");
        }
        ContentDisposition disposition;
        try {
            disposition = ContentDisposition.parse(raw);
        }
        catch (IllegalArgumentException failure) {
            throw ConversationException.validation("body");
        }
        if (!disposition.isFormData() || !name.equals(disposition.getName())
                || !VoiceMultipartHeaders.hasExpectedDispositionParameters(raw, file)) {
            throw ConversationException.validation(name);
        }
        return part;
    }

    /** 생략 가능하거나 단일 text/plain인 키 헤더를 확인하고, UUID 읽기 실패는 저장소 장애로 처리한다. */
    private UUID readKey(Part part) {
        var contentTypes = part.getHeaders(HttpHeaders.CONTENT_TYPE);
        if (contentTypes.size() > 1 || contentTypes.stream().anyMatch(type -> !hasMediaType(type, MediaType.TEXT_PLAIN))) {
            throw ConversationException.validation("clientRequestId");
        }
        try (var input = part.getInputStream()) {
            return StartConversationRequest.parseUuid(new String(input.readNBytes(37), StandardCharsets.US_ASCII), "clientRequestId");
        }
        catch (IOException failure) {
            throw new VoiceValidationException(TEMP_STORAGE_FAILED);
        }
    }

    /** 파싱된 로컬 파트에서 해시·디코더용 원본을 읽으며 읽기 실패는 저장소 장애로 처리한다. */
    private byte[] readAudio(Part part) {
        try (var input = part.getInputStream()) {
            return voice.readBounded(input);
        }
        catch (IOException failure) {
            throw new VoiceValidationException(TEMP_STORAGE_FAILED);
        }
        catch (VoiceValidationException failure) {
            if (failure.reason() == INPUT_READ_FAILED) {
                throw new VoiceValidationException(TEMP_STORAGE_FAILED);
            }
            throw failure;
        }
    }

    /** 파트의 MIME 타입이 정확히 일치하고 모든 매개변수 값이 완전할 때만 허용한다. */
    private boolean hasMediaType(String contentType, MediaType expected) {
        if (contentType == null) {
            return false;
        }
        try {
            var actual = MediaType.parseMediaType(contentType);
            return actual.equalsTypeAndSubtype(expected) && VoiceMultipartHeaders.hasValidParameters(actual);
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
