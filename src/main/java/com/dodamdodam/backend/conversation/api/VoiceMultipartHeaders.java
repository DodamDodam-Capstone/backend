package com.dodamdodam.backend.conversation.api;

import java.util.regex.Pattern;
import org.apache.tomcat.util.http.parser.HttpParser;
import org.springframework.http.MediaType;

/** 음성 요청과 각 파트에서 토큰과 인용 문자열의 끝을 같은 규칙으로 판정한다. */
public final class VoiceMultipartHeaders {

    // RFC 2046 §5.1.1. 공백은 마지막 문자를 제외한 위치에만 허용한다.
    private static final Pattern BOUNDARY = Pattern.compile("[a-zA-Z0-9'()+_,./:=? -]{0,69}[a-zA-Z0-9'()+_,./:=?-]");

    private VoiceMultipartHeaders() { }

    /** Tomcat이 boundary로 해석하는 확장 키는 거부하고 누락은 기존 본문 검증에 맡긴다. */
    public static boolean hasValidMultipartParameters(MediaType type) {
        if (type.getParameter("boundary*") != null || !hasValidParameters(type)) {
            return false;
        }
        var boundary = type.getParameter("boundary");
        if (boundary == null) {
            return true;
        }
        if (boundary.startsWith("\"")) {
            boundary = boundary.substring(1, boundary.length() - 1);
        }
        return BOUNDARY.matcher(boundary).matches();
    }

    /** Spring이 보존한 Content-Type 값의 마지막 따옴표가 이스케이프된 경우도 거절한다. */
    public static boolean hasValidParameters(MediaType type) {
        return type.getParameters().values().stream().allMatch(value -> valueEnd(value, 0) == value.length());
    }

    /** 파싱으로 중복 선언과 빈 값의 구분이 사라지기 전에 원본 Content-Disposition을 검사한다. */
    static boolean hasExpectedDispositionParameters(String header, boolean file) {
        int names = 0;
        int filenames = 0;
        int position = header.indexOf(';');
        while (position >= 0 && position < header.length()) {
            if (header.charAt(position) != ';') {
                return false;
            }
            int start = skipWhitespace(header, position + 1);
            int end = tokenEnd(header, start);
            int equals = skipWhitespace(header, end);
            if (start == end || equals == header.length() || header.charAt(equals) != '=') {
                return false;
            }
            var name = header.substring(start, end);
            if ("name".equalsIgnoreCase(name)) {
                names++;
            } else if ("filename".equalsIgnoreCase(name) || "filename*".equalsIgnoreCase(name)) {
                filenames++;
            }

            int next = valueEnd(header, skipWhitespace(header, equals + 1));
            if (next < 0) {
                return false;
            }
            position = skipWhitespace(header, next);
        }
        return names == 1 && filenames == (file ? 1 : 0);
    }

    /** 값 직후의 위치를 반환한다. 값이 없거나 인용 문자열이 닫히지 않으면 -1이다. */
    private static int valueEnd(String header, int start) {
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
    private static int tokenEnd(String header, int position) {
        while (position < header.length() && HttpParser.isToken(header.charAt(position))) {
            position++;
        }
        return position;
    }

    /** 매개변수 구분자 주위에서는 공백과 수평 탭만 허용한다. */
    private static int skipWhitespace(String header, int position) {
        while (position < header.length() && (header.charAt(position) == ' ' || header.charAt(position) == '\t')) {
            position++;
        }
        return position;
    }
}
