package com.dodamdodam.backend.conversation.api;

import jakarta.servlet.http.HttpServletRequest;
import java.util.regex.Pattern;
import org.apache.tomcat.util.http.parser.HttpParser;
import org.springframework.http.MediaType;

import static com.dodamdodam.backend.global.web.HttpMediaTypes.skipWhitespace;
import static com.dodamdodam.backend.global.web.HttpMediaTypes.tokenEnd;
import static com.dodamdodam.backend.global.web.HttpMediaTypes.valueEnd;

/** 음성 요청과 각 파트에서 토큰과 인용 문자열의 끝을 같은 규칙으로 판정한다. */
public final class VoiceMultipartHeaders {

    static final String BOUNDARY_ATTRIBUTE = VoiceMultipartHeaders.class.getName() + ".boundary";

    // RFC 2046 §5.1.1. 공백은 마지막 문자를 제외한 위치에만 허용한다.
    private static final Pattern BOUNDARY = Pattern.compile("[a-zA-Z0-9'()+_,./:=? -]{0,69}[a-zA-Z0-9'()+_,./:=?-]");

    private VoiceMultipartHeaders() { }

    /** 헤더에서 검증한 경계값을 본문 파서와 파트 수 검사에 그대로 전달한다. 누락은 본문 오류다. */
    public static boolean prepareBoundary(HttpServletRequest request, MediaType type) {
        if (type.getParameter("boundary*") != null) {
            return false;
        }
        var boundary = type.getParameter("boundary");
        if (boundary == null) {
            return true;
        }
        if (boundary.startsWith("\"")) {
            boundary = HttpParser.unquote(boundary);
        }
        if (boundary == null || !BOUNDARY.matcher(boundary).matches()) {
            return false;
        }
        request.setAttribute(BOUNDARY_ATTRIBUTE, boundary);
        return true;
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
}
