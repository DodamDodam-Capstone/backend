package com.dodamdodam.backend.conversation.api;

import com.dodamdodam.backend.global.web.HttpMediaTypes;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.List;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.util.MimeTypeUtils;

/** 발화 접수 전에 선택한 UTF-8 JSON을 MVC 성공 응답과 예외 처리에 동일하게 적용한다. */
final class VoiceTurnJsonRequest extends HttpServletRequestWrapper {

    // RFC 9110 §12.4.2. Spring이 실수로 읽을 수 있는 지수 표기 등은 가중치가 아니다.
    private static final Pattern QUALITY = Pattern.compile("0(?:\\.[0-9]{0,3})?|1(?:\\.0{0,3})?");
    // 인용 문자열 내부의 쉼표와 다른 매개변수처럼 보이는 텍스트는 건너뛴다.
    private static final String QUOTED = "\"(?:[^\"\\\\]++|\\\\.)*+\"";
    private static final Pattern RANGE_PART = Pattern.compile("(?i)" + QUOTED
            + "|(?:^|,)[ \\t]*(\\*)[ \\t]*(?=[,;]|$)"
            + "|;[ \\t]*charset[ \\t]*=[ \\t]*(" + QUOTED + "|[^\",; \\t]++)(?=[ \\t]*(?:[,;]|$))");
    private static final Comparator<MediaType> PRECEDENCE = Comparator.comparing(MediaType::isConcrete)
            .thenComparing(type -> !type.isWildcardType())
            .thenComparing(type -> type.getCharset() != null)
            .thenComparingDouble(MediaType::getQualityValue);

    /** 원본 요청의 본문과 인증 정보는 그대로 위임한다. */
    private VoiceTurnJsonRequest(HttpServletRequest request) {
        super(request);
    }

    /** Accept 생략은 허용하고 명시된 범위 중 실제 응답을 허용하는 값이 없으면 거절한다. */
    static @Nullable HttpServletRequest negotiate(HttpServletRequest request) {
        var values = Collections.list(request.getHeaders(HttpHeaders.ACCEPT));
        if (values.isEmpty()) {
            return request;
        }
        List<MediaType> ranges;
        try {
            ranges = MediaType.parseMediaTypes(values.stream().map(VoiceTurnJsonRequest::normalizeRanges).toList());
            // Spring MVC와 같은 범위 개수 제한을 적용한다.
            MimeTypeUtils.sortBySpecificity(ranges);
        }
        catch (IllegalArgumentException malformed) {
            return null;
        }
        MediaType best = null;
        for (var range : ranges) {
            var quality = range.getParameter("q");
            if (!VoiceMultipartHeaders.hasValidParameters(range)
                    || (quality != null && !QUALITY.matcher(quality).matches())) {
                return null;
            }
            if (matchesJson(range) && (best == null || PRECEDENCE.compare(range, best) > 0)) {
                best = range;
            }
        }
        return best != null && best.getQualityValue() > 0 ? new VoiceTurnJsonRequest(request) : null;
    }

    /** Spring이 단독 별표와 작은따옴표를 관대하게 해석하기 전에 원본 범위와 문자셋을 판정한다. */
    private static String normalizeRanges(String header) {
        var matcher = RANGE_PART.matcher(header);
        var result = new StringBuilder();
        while (matcher.find()) {
            if (matcher.group(1) != null) {
                throw new IllegalArgumentException("미디어 범위의 와일드카드는 */* 형식이어야 합니다.");
            }
            var value = matcher.group(2);
            if (value != null) {
                // 불일치 범위도 삭제하지 않아 다른 매개변수·가중치와 범위 개수 검사가 유지된다.
                boolean utf8 = StandardCharsets.UTF_8.equals(HttpMediaTypes.charset(value));
                matcher.appendReplacement(result, utf8 ? ";charset=UTF-8" : ";charset=US-ASCII");
            }
        }
        return matcher.appendTail(result).toString();
    }

    /** q는 가중치다. 서버가 제공하는 미디어 타입 매개변수는 UTF-8 문자셋뿐이다. */
    private static boolean matchesJson(MediaType range) {
        if (!range.includes(MediaType.APPLICATION_JSON)) {
            return false;
        }
        var parameters = range.removeQualityValue().getParameters();
        return parameters.isEmpty() || (parameters.size() == 1 && StandardCharsets.UTF_8.equals(range.getCharset()));
    }

    /** 오류 응답에서 MVC가 지원하지 않는 원래 프로필이나 문자셋을 다시 선택하지 않게 한다. */
    @Override
    public @Nullable String getHeader(String name) {
        return HttpHeaders.ACCEPT.equalsIgnoreCase(name) ? MediaType.APPLICATION_JSON_VALUE : super.getHeader(name);
    }

    /** 여러 줄의 Accept도 협상된 한 가지 응답으로 전달한다. */
    @Override
    public Enumeration<String> getHeaders(String name) {
        return HttpHeaders.ACCEPT.equalsIgnoreCase(name)
                ? Collections.enumeration(List.of(MediaType.APPLICATION_JSON_VALUE)) : super.getHeaders(name);
    }
}
