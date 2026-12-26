package com.dodamdodam.backend.conversation.infrastructure;

import java.nio.ByteBuffer;

/** 동일 FFmpeg demuxer를 쓰는 Matroska와 WebM을 EBML DocType으로 구분한다. */
final class WebmHeader {

    private static final int EBML = 0x1A45DFA3;
    private static final int DOC_TYPE = 0x4282;
    private static final int SEGMENT = 0x18538067;

    /** 헤더의 직접 자식인 유일한 DocType과 첫 Segment의 선언 길이를 확인한다. */
    static boolean isWebm(byte[] bytes) {
        var data = ByteBuffer.wrap(bytes);
        if (readVint(data, true, 4) != EBML) {
            return false;
        }
        var size = readVint(data, false, 8);
        if (size < 0 || size > data.remaining()) {
            return false;
        }
        int headerEnd = data.position() + (int) size;
        data.limit(headerEnd);
        boolean webm = false;
        while (data.hasRemaining()) {
            long id = readVint(data, true, 4);
            long length = readVint(data, false, 8);
            if (id < 0 || length < 0 || length > data.remaining()) {
                return false;
            }
            int start = data.position();
            if (id == DOC_TYPE) {
                if (webm || length != 4 || data.getInt(start) != 0x7765626D) {
                    return false;
                }
                webm = true;
            }
            data.position(start + (int) length);
        }
        data.limit(bytes.length);
        if (!webm || readVint(data, true, 4) != SEGMENT) {
            return false;
        }
        size = readVint(data, false, 8);
        // MediaRecorder의 열린 Segment는 길이 미지정을 사용한다.
        return size == -2 || (size >= 0 && size <= data.remaining());
    }

    /** 가변 길이 정수를 읽고 잘린 값과 미지정 크기를 구분한다. */
    private static long readVint(ByteBuffer data, boolean id, int maxWidth) {
        if (!data.hasRemaining()) {
            return -1;
        }
        int first = Byte.toUnsignedInt(data.get());
        int width = Integer.numberOfLeadingZeros(first) - 23;
        if (width > maxWidth || data.remaining() < width - 1) {
            return -1;
        }
        long value = id ? first : first & (0xFF >>> width);
        for (int i = 1; i < width; i++) {
            value = (value << 8) | Byte.toUnsignedInt(data.get());
        }
        if (!id && value == (1L << (7 * width)) - 1) {
            return -2;
        }
        return value;
    }
}
