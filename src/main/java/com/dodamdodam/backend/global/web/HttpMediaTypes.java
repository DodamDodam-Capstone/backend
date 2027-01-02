package com.dodamdodam.backend.global.web;

import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import org.apache.tomcat.util.http.parser.HttpParser;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;

/** 요청과 응답 협상에서 원본 미디어 타입 매개변수를 같은 규칙으로 해석한다. */
public final class HttpMediaTypes {

    private HttpMediaTypes() { }

    /** 동일한 값이라도 여러 줄로 보낸 Content-Type은 단일 타입으로 해석하지 않는다. */
    static @Nullable String singleContentType(HttpServletRequest request) {
        var headers = request.getHeaders(HttpHeaders.CONTENT_TYPE);
        if (headers != null && headers.hasMoreElements()) {
            headers.nextElement();
            if (headers.hasMoreElements()) {
                throw new IllegalArgumentException("Content-Type은 한 번만 지정할 수 있습니다.");
            }
        }
        return request.getContentType();
    }

    /** Spring이 매개변수의 공백과 인용 부호를 정리하기 전에 원본을 검사한다. */
    public static MediaType parseContentType(String header) {
        checkParameters(header);
        return MediaType.parseMediaType(header);
    }

    /** Accept와 Content-Type의 이름과 값은 공백 없이 등호로 연결한다(RFC 9110 §5.6.6). */
    public static void checkParameters(String header) {
        int separator = header.indexOf(';');
        while (separator >= 0) {
            int start = skipWhitespace(header, separator + 1);
            // 빈 매개변수와 목록 구분자는 허용한다. 범위 자체는 Spring이 검사한다.
            if (start == header.length() || header.charAt(start) == ',' || header.charAt(start) == ';') {
                separator = header.indexOf(';', start);
                continue;
            }
            int equals = tokenEnd(header, start);
            if (equals == start || equals == header.length() || header.charAt(equals) != '=') {
                throw new IllegalArgumentException("미디어 타입 매개변수 이름이 잘못되었습니다.");
            }
            int end = valueEnd(header, equals + 1);
            if (end < 0) {
                throw new IllegalArgumentException("미디어 타입 매개변수 값이 잘못되었습니다.");
            }
            int next = skipWhitespace(header, end);
            if (next < header.length() && header.charAt(next) != ';' && header.charAt(next) != ',') {
                throw new IllegalArgumentException("미디어 타입 매개변수 구분자가 잘못되었습니다.");
            }
            separator = header.indexOf(';', next);
        }
    }

    /** 값 직후의 위치를 반환한다. 값이 없거나 인용 문자열이 닫히지 않으면 -1이다. */
    public static int valueEnd(String header, int start) {
        if (start == header.length() || header.charAt(start) != '"') {
            int end = tokenEnd(header, start);
            return end == start ? -1 : end;
        }
        for (int i = start + 1; i < header.length(); i++) {
            char character = header.charAt(i);
            if (character == '"') {
                return i + 1;
            }
            if (character == '\\') {
                if (++i == header.length()) {
                    return -1;
                }
                character = header.charAt(i);
            }
            if (character != '\t' && HttpParser.isControl(character)) {
                return -1;
            }
        }
        return -1;
    }

    /** 서블릿 컨테이너의 HTTP 토큰 문자만 소비한다. */
    public static int tokenEnd(String header, int position) {
        while (position < header.length() && HttpParser.isToken(header.charAt(position))) {
            position++;
        }
        return position;
    }

    /** 매개변수 구분자 주위에서는 공백과 수평 탭만 허용한다. */
    public static int skipWhitespace(String header, int position) {
        while (position < header.length() && (header.charAt(position) == ' ' || header.charAt(position) == '\t')) {
            position++;
        }
        return position;
    }

    /** RFC 9110 §5.6.4에 따라 큰따옴표만 벗긴다. 작은따옴표는 이름의 일부이며 미지원 이름은 null이다. */
    public static @Nullable Charset charset(String value) {
        var name = value.startsWith("\"") ? HttpParser.unquote(value) : value;
        if (name == null || name.isEmpty() || !HttpParser.isToken(name)) {
            throw new IllegalArgumentException("문자셋 이름이 올바른 HTTP 토큰이 아닙니다.");
        }
        return Charset.forName(name, null);
    }

    /** JSON 요청은 문자셋 생략 또는 UTF-8만 허용한다. */
    static boolean isUtf8Json(MediaType type) {
        var value = type.getParameter("charset");
        return type.equalsTypeAndSubtype(MediaType.APPLICATION_JSON)
                && (value == null || StandardCharsets.UTF_8.equals(charset(value)));
    }
}
