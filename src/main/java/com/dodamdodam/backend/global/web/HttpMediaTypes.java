package com.dodamdodam.backend.global.web;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import org.apache.tomcat.util.http.parser.HttpParser;
import org.jspecify.annotations.Nullable;
import org.springframework.http.MediaType;

/** 요청과 응답 협상에서 HTTP 문자셋 매개변수를 같은 규칙으로 해석한다. */
public final class HttpMediaTypes {

    private HttpMediaTypes() { }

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
