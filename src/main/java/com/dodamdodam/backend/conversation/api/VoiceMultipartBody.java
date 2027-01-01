package com.dodamdodam.backend.conversation.api;

import com.dodamdodam.backend.conversation.exception.ConversationException;
import jakarta.servlet.http.Part;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferMatcher;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;

/** Tomcat이 생략하거나 펼친 파트를 구분하기 위해 외부 경계와 본문 길이만 추적한다. */
final class VoiceMultipartBody {

    private enum State { CONTENT, MARKER, DASH, PADDING, LINE_FEED, HEADERS, CLOSING, CLOSING_LF, EPILOGUE }

    private final DataBufferMatcher marker;
    private final DataBufferMatcher headers;
    private final int markerLength;
    private long payloadBytes;
    private State state = State.CONTENT;
    private int count;
    private long payloadStart;

    /** 가상 CRLF로 첫 줄부터 이후 줄까지 같은 줄 시작 조건을 적용한다. */
    VoiceMultipartBody(String boundary) {
        var prefix = ("\r\n--" + boundary).getBytes(StandardCharsets.US_ASCII);
        markerLength = prefix.length;
        marker = DataBufferMatcher.of(prefix);
        marker.match(DefaultDataBufferFactory.sharedInstance.wrap(new byte[] {'\r', '\n'}));
        headers = DataBufferMatcher.of(new byte[] {'\r', '\n', '\r', '\n'}, prefix);
    }

    /** 원본 버퍼 위치와 파일 바이트를 유지하고 구분자에 전송 공백이 붙은 조각만 복사한다. */
    ByteBuffer normalize(ByteBuffer bytes, long rawBytes) {
        if (state == State.EPILOGUE) {
            return bytes;
        }
        var data = DefaultDataBufferFactory.sharedInstance.wrap(bytes);
        ByteBuffer output = null;
        int start = 0;
        while (data.readableByteCount() > 0 && state != State.EPILOGUE) {
            if (state == State.CONTENT || state == State.HEADERS) {
                if (!findSectionEnd(data, rawBytes)) {
                    break;
                }
            }
            else if ((state == State.MARKER || state == State.PADDING) && isPadding(data.getByte(data.readPosition()))) {
                if (data.readPosition() > start) {
                    if (output == null) {
                        output = ByteBuffer.allocate(bytes.remaining());
                    }
                    output.put(bytes.slice(bytes.position() + start, data.readPosition() - start));
                }
                do {
                    data.read();
                } while (data.readableByteCount() > 0 && isPadding(data.getByte(data.readPosition())));
                start = data.readPosition();
                state = State.PADDING;
            }
            else {
                readDelimiter(data.read());
            }
        }
        var tail = start == 0 ? bytes : bytes.slice(bytes.position() + start, bytes.remaining() - start);
        return output == null ? tail : output.put(tail).flip();
    }

    /** 헤더는 해석하지 않고 끝만 찾는다. 헤더 안에서 다음 경계가 먼저 나오면 구조 오류다. */
    private boolean findSectionEnd(DataBuffer data, long rawBytes) {
        int end = (state == State.HEADERS ? headers : marker).match(data);
        if (end < 0) {
            return false;
        }
        data.readPosition(end + 1);
        long offset = rawBytes - data.readableByteCount();
        if (state == State.HEADERS) {
            if (data.getByte(end) != '\n') {
                throw ConversationException.validation("body");
            }
            payloadStart = offset;
            state = State.CONTENT;
        }
        else {
            // 첫 구분자 앞의 preamble은 파트 본문에 속하지 않는다.
            if (count > 0) {
                payloadBytes += offset - markerLength - payloadStart;
            }
            state = State.MARKER;
        }
        return true;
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
