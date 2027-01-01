package com.dodamdodam.backend.global.web;

import com.dodamdodam.backend.conversation.api.VoiceMultipartHeaders;
import com.dodamdodam.backend.conversation.exception.ConversationException;
import com.dodamdodam.backend.global.error.ApiErrorResponses;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.util.StringUtils;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.json.JsonMapper;

@NullMarked
public class Part2ContentTypeGuardFilter extends OncePerRequestFilter {

    private static final RequestMatcher START = PathPatternRequestMatcher.withDefaults()
            .matcher(HttpMethod.POST, "/api/v1/children/{childId}/conversations");
    private static final RequestMatcher TURN = PathPatternRequestMatcher.withDefaults()
            .matcher(HttpMethod.POST, "/api/v1/children/{childId}/conversations/{conversationId}/turns");
    private static final RequestMatcher EMPTY_BODY_ACTION = PathPatternRequestMatcher.withDefaults()
            .matcher(HttpMethod.POST, "/api/v1/children/{childId}/conversations/{conversationId}/{action:resume|end}");
    private final JsonMapper jsonMapper;
    private final long maxVoiceRequestSize;

    /** Security 체인에서 서블릿의 multipart 전체 한도를 바이트 단위로 받으며 음수는 한도 없음이다. */
    public Part2ContentTypeGuardFilter(JsonMapper jsonMapper, long maxVoiceRequestSize) {
        this.jsonMapper = jsonMapper;
        this.maxVoiceRequestSize = maxVoiceRequestSize;
    }

    /** 대화 시작·발화와 미지원 multipart를 검사하며 이어하기·종료 POST의 본문 판정은 인증 뒤에 맡긴다. */
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !START.matches(request) && !TURN.matches(request)
                && (!StringUtils.startsWithIgnoreCase(request.getContentType(), "multipart/")
                        || EMPTY_BODY_ACTION.matches(request));
    }

    /** CSRF·인증 전에 전송 헤더를 검사하고 본문·구조 검증은 후속 처리에 남긴다. */
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        boolean voiceTurn = TURN.matches(request);
        var contentType = voiceTurn ? singleContentType(request) : request.getContentType();
        if (!supportsContentType(contentType, voiceTurn)) {
            if (voiceTurn) {
                var error = ConversationException.audioUnsupported();
                ApiErrorResponses.write(jsonMapper, response, 415, error.code(), error.getMessage());
            } else {
                ApiErrorResponses.write(jsonMapper, response, 415,
                        "UNSUPPORTED_MEDIA_TYPE", "지원하지 않는 Content-Type입니다.");
            }
            return;
        }
        if (voiceTurn && maxVoiceRequestSize >= 0 && request.getContentLengthLong() > maxVoiceRequestSize) {
            var error = ConversationException.audioTooLarge();
            ApiErrorResponses.write(jsonMapper, response, 413, error.code(), error.getMessage());
            return;
        }
        // JSON과 multipart 본문은 CSRF와 로그인 검사를 통과한 뒤 처리한다.
        filterChain.doFilter(request, response);
    }

    /** 발화의 Content-Type은 동일한 값의 반복을 포함해 정확히 한 줄이어야 한다. */
    private @Nullable String singleContentType(HttpServletRequest request) {
        var values = request.getHeaders(HttpHeaders.CONTENT_TYPE);
        if (values == null || !values.hasMoreElements()) {
            return null;
        }
        var value = values.nextElement();
        return values.hasMoreElements() ? null : value;
    }

    /** multipart/form-data는 발화 POST에만 허용하며 대화 시작에는 UTF-8 JSON을 허용한다. */
    private boolean supportsContentType(@Nullable String contentType, boolean voiceTurn) {
        if (contentType == null) {
            return false;
        }
        try {
            var type = MediaType.parseMediaType(contentType);
            if (voiceTurn) {
                // Tomcat은 boundary*를 boundary와 같은 키로 해석한다.
                return type.equalsTypeAndSubtype(MediaType.MULTIPART_FORM_DATA)
                        && type.getParameter("boundary*") == null && VoiceMultipartHeaders.hasValidParameters(type);
            }
            return type.equalsTypeAndSubtype(MediaType.APPLICATION_JSON)
                    && (type.getCharset() == null || StandardCharsets.UTF_8.equals(type.getCharset()));
        }
        catch (IllegalArgumentException invalid) {
            return false;
        }
    }
}
