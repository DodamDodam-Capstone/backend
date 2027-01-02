package com.dodamdodam.backend.conversation.api;

import com.dodamdodam.backend.conversation.exception.ConversationException;
import jakarta.servlet.http.Part;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.regex.Pattern;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferMatcher;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.util.StringUtils;

/** 외부 경계와 파트 헤더를 Tomcat에 맞춰 전달하고 원본 본문 길이를 대조한다. */
final class VoiceMultipartBody {

    private enum State { PREAMBLE, CONTENT, MARKER, DASH, PADDING, LINE_FEED, HEADERS, CLOSING, CLOSING_LF, EPILOGUE }

    private static final Pattern HEADER_END = Pattern.compile("\r\n(?![ \t])");
    private final DataBufferMatcher marker;
    private final DataBufferMatcher headers;
    private final int markerLength;
    private final int maxHeaderSize;
    private final StringBuilder headerText = new StringBuilder();
    private State state = State.PREAMBLE;
    private int count;
    private long payloadBytes;
    private long payloadStart;

    /** 가상 CRLF로 첫 줄부터 이후 줄까지 같은 줄 시작 조건을 적용한다. */
    VoiceMultipartBody(String boundary, int maxHeaderSize) {
        this.maxHeaderSize = maxHeaderSize;
        var prefix = ("\r\n--" + boundary).getBytes(StandardCharsets.US_ASCII);
        markerLength = prefix.length;
        marker = DataBufferMatcher.of(prefix);
        marker.match(DefaultDataBufferFactory.sharedInstance.wrap(new byte[] {'\r', '\n'}));
        headers = DataBufferMatcher.of(new byte[] {'\r', '\n', '\r', '\n'}, prefix);
    }

    /** 원본 버퍼 위치와 파일 바이트를 유지하며 Tomcat에 전달할 조각만 정규화한다. */
    ByteBuffer normalize(ByteBuffer bytes, long rawBytes) {
        if (!bytes.hasRemaining() || state == State.EPILOGUE) {
            return bytes;
        }
        var data = DefaultDataBufferFactory.sharedInstance.wrap(bytes);
        var source = bytes.slice();
        ByteBuffer output = null;
        if (state == State.PREAMBLE) {
            // Tomcat은 줄 중간의 --boundary도 첫 경계로 인식하므로 실제 첫 경계부터 전달한다.
            int end = marker.match(data);
            if (end < 0) {
                return source.limit(0);
            }
            data.readPosition(end + 1);
            int start = data.readPosition() - (markerLength - 2);
            if (start < 0) {
                // 이전 조각에서 이미 소비한 경계 부분만 복원한다. 가상 CRLF는 제외한다.
                output = ByteBuffer.allocate(source.remaining() - start).put(marker.delimiter(), 2, -start);
            }
            else {
                source.position(start);
            }
            state = State.MARKER;
        }
        while (data.readableByteCount() > 0 && state != State.EPILOGUE) {
            if (state == State.CONTENT) {
                int end = marker.match(data);
                if (end < 0) {
                    break;
                }
                data.readPosition(end + 1);
                payloadBytes += rawBytes - data.readableByteCount() - markerLength - payloadStart;
                state = State.MARKER;
            }
            else if (state == State.HEADERS) {
                output = readHeaders(data, source, output, rawBytes);
            }
            else if ((state == State.MARKER || state == State.PADDING) && isPadding(data.getByte(data.readPosition()))) {
                if (data.readPosition() > source.position()) {
                    output = copyUntil(source, output, data.readPosition());
                }
                do {
                    data.read();
                } while (data.readableByteCount() > 0 && isPadding(data.getByte(data.readPosition())));
                source.position(data.readPosition());
                state = State.PADDING;
            }
            else {
                readDelimiter(data.read());
            }
        }
        return output == null ? source : output.put(source).flip();
    }

    /** 파트 헤더만 커넥터 한도까지 모은다. 파일 바이트는 헤더 처리에서 제외한다. */
    private ByteBuffer readHeaders(DataBuffer data, ByteBuffer source, ByteBuffer output, long rawBytes) {
        int start = data.readPosition();
        int carried = headerText.length();
        int end = headers.match(data);
        int limit = end < 0 ? data.writePosition() : end + 1;
        if (maxHeaderSize >= 0 && carried + limit - start > maxHeaderSize) {
            throw ConversationException.validation("body");
        }
        while (data.readPosition() < limit) {
            headerText.append((char) Byte.toUnsignedInt(data.read()));
        }
        if (end < 0) {
            if (start > source.position()) {
                output = copyUntil(source, output, start);
            }
            source.position(limit);
            return output;
        }
        if (data.getByte(end) != '\n') {
            throw ConversationException.validation("body");
        }
        if (normalizeHeaders() || carried > 0) {
            // 이전 조각에 걸친 헤더는 항상 이번 조각의 처음에서 이어진다.
            output = carried > 0 ? ByteBuffer.allocate(source.remaining() + carried) : copyUntil(source, output, start);
            output.put(headerText.toString().getBytes(StandardCharsets.ISO_8859_1));
            source.position(limit);
        }
        headerText.setLength(0);
        payloadStart = rawBytes - data.readableByteCount();
        state = State.CONTENT;
        return output;
    }

    /** 변경이 필요한 조각만 복사하고 원본의 다음 전송 위치를 갱신한다. */
    private static ByteBuffer copyUntil(ByteBuffer source, ByteBuffer output, int end) {
        if (output == null) {
            output = ByteBuffer.allocate(source.remaining());
        }
        output.put(source.slice(source.position(), end - source.position()));
        source.position(end);
        return output;
    }

    /** 접힌 줄까지 한 헤더로 읽어 Tomcat이 내부 파일이나 파트별 길이를 먼저 해석하지 않게 한다. */
    private boolean normalizeHeaders() {
        boolean changed = false;
        boolean typeSeen = false;
        var lines = HEADER_END.matcher(headerText);
        int start = 0;
        while (lines.find()) {
            var line = headerText.substring(start, lines.start());
            int colon = line.indexOf(':');
            if (colon >= 0) {
                var name = line.substring(0, colon).trim();
                if ("Content-Length".equalsIgnoreCase(name)) {
                    // RFC 7578 §4.8에 따라 이름만 바꿔 무시하되 원래 헤더 길이는 보존한다.
                    headerText.setCharAt(start + line.indexOf(name), 'X');
                    changed = true;
                }
                else if (!typeSeen && "Content-Type".equalsIgnoreCase(name)) {
                    // Tomcat은 첫 값으로만 중첩 여부를 정한다. 중복 선언은 기존 필드 검증에 맡긴다.
                    typeSeen = true;
                    if (StringUtils.startsWithIgnoreCase(line.substring(colon + 1).trim(), "multipart/mixed")) {
                        throw ConversationException.validation("body");
                    }
                }
            }
            start = lines.end();
        }
        return changed;
    }

    /** 종료 표시는 경계에 바로 붙어야 하고, 줄이 끝난 뒤에만 epilogue를 허용한다. */
    private void readDelimiter(byte value) {
        if (state == State.MARKER && value == '-') {
            state = State.DASH;
        }
        else if (state == State.DASH && value == '-') {
            state = State.CLOSING;
        }
        else if (state == State.CLOSING && isPadding(value)) {
            return;
        }
        else if (value == '\r' && (state == State.MARKER || state == State.PADDING || state == State.CLOSING)) {
            state = state == State.CLOSING ? State.CLOSING_LF : State.LINE_FEED;
        }
        else if (value == '\n' && (state == State.CLOSING || state == State.CLOSING_LF)) {
            state = State.EPILOGUE;
        }
        else if (value == '\n' && (state == State.MARKER || state == State.PADDING || state == State.LINE_FEED)) {
            count++;
            state = State.HEADERS;
        }
        else {
            throw ConversationException.validation("body");
        }
    }

    /** MIME 전송 공백은 SP와 HTAB만 허용한다. */
    private static boolean isPadding(byte value) {
        return value == ' ' || value == '\t';
    }

    /** Tomcat이 종료 표시 직후 읽기를 멈춰도 줄 끝까지는 확인한다. */
    boolean needsClosingLine() {
        return state == State.CLOSING || state == State.CLOSING_LF;
    }

    /** EOF에서는 닫는 줄의 CRLF를 생략할 수 있다. 중첩 파트를 펼치면 내부 헤더만큼 본문이 줄어든다. */
    boolean matches(Collection<Part> parts) {
        return (state == State.CLOSING || state == State.EPILOGUE)
                && count == parts.size() && payloadBytes == parts.stream().mapToLong(Part::getSize).sum();
    }
}
