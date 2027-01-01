package com.dodamdodam.backend.conversation.api;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.List;
import java.util.regex.Pattern;
import org.apache.tomcat.util.http.parser.HttpParser;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpHeaders;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.util.MimeTypeUtils;

/** 발화 접수 전에 선택한 UTF-8 JSON을 MVC 성공 응답과 예외 처리에 동일하게 적용한다. */
final class VoiceTurnJsonRequest extends HttpServletRequestWrapper {

    // RFC 9110 §12.4.2. Spring이 실수로 읽을 수 있는 지수 표기 등은 가중치가 아니다.
    private static final Pattern QUALITY = Pattern.compile("0(?:\\.[0-9]{0,3})?|1(?:\\.0{0,3})?");
    // 인용 문자열 내부의 쉼표와 다른 매개변수처럼 보이는 텍스트는 건너뛴다.
    private static final String QUOTED = "\"(?:[^\"\\\\]++|\\\\.)*+\"";
    private static final Pattern CHARSET = Pattern.compile(
            "(?i)" + QUOTED + "|;[ \\t]*charset[ \\t]*=[ \\t]*(" + QUOTED + "|[^\",; \\t]++)(?=[ \\t]*(?:[,;]|$))");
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
            ranges = parseRanges(values);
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

    /** JDK 미지원 문자셋은 UTF-8과 불일치하도록 두고 나머지 매개변수와 가중치는 그대로 검증한다. */
    private static List<MediaType> parseRanges(List<String> values) {
        try {
            return MediaType.parseMediaTypes(values);
        }
        catch (InvalidMediaTypeException ignored) {
            return MediaType.parseMediaTypes(values.stream().map(VoiceTurnJsonRequest::maskUnsupportedCharsets).toList());
        }
    }

    /** 다른 후보의 우선순위와 전체 범위 수를 유지하도록 미지원 이름만 UTF-8 외의 문자셋으로 치환한다. */
    private static String maskUnsupportedCharsets(String header) {
        var matcher = CHARSET.matcher(header);
        var result = new StringBuilder();
        while (matcher.find()) {
            var value = matcher.group(1);
            if (value == null) {
                continue;
            }
            try {
                // 다른 범위가 실패했더라도 Spring이 이미 해석할 수 있는 선언은 그대로 둔다.
                MediaType.parseMediaType(MediaType.APPLICATION_JSON_VALUE + matcher.group());
            }
            catch (InvalidMediaTypeException unsupported) {
                var name = value.startsWith("\"") ? HttpParser.unquote(value) : value;
                if (name == null || name.isEmpty() || !HttpParser.isToken(name)) {
                    throw unsupported;
                }
                matcher.appendReplacement(result, ";charset=US-ASCII");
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
