package com.dodamdodam.backend.conversation.infrastructure;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/** WebM DocType과 원본 Segment에 선언된 Opus 오디오 트랙을 검증한다. */
record WebmHeader(int tracks, int headerEnd, int segmentStart, int segmentEnd) {

    private static final WebmHeader INVALID = new WebmHeader(0, 0, 0, 0);
    private static final int EBML = 0x1A45DFA3;
    private static final int DOC_TYPE = 0x4282;
    private static final int SEGMENT = 0x18538067;
    private static final int SEEK_HEAD = 0x114D9B74;
    private static final int INFO = 0x1549A966;
    private static final int TRACKS = 0x1654AE6B;
    private static final int CLUSTER = 0x1F43B675;
    private static final int CUES = 0x1C53BB6B;
    private static final int ATTACHMENTS = 0x1941A469;
    private static final int CHAPTERS = 0x1043A770;
    private static final int TAGS = 0x1254C367;
    private static final int VOID = 0xEC;
    private static final int TRACK_ENTRY = 0xAE;
    private static final int TRACK_TYPE = 0x83;
    private static final int CODEC_ID = 0x86;
    private static final int AUDIO_TRACK = 2;
    private static final byte[] WEBM_DOC_TYPE = "webm".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] OPUS_CODEC = "A_OPUS".getBytes(StandardCharsets.US_ASCII);
    private static final long UNKNOWN_SIZE = -2;

    /** 트랙과 검증한 원본 구간을 함께 반환한다. 유효하지 않은 파일의 트랙 수는 0이다. */
    static WebmHeader parse(byte[] bytes) {
        var data = ByteBuffer.wrap(bytes);
        if (!readWebmDocType(data)) {
            return INVALID;
        }
        int headerEnd = data.position();
        if (!skipRootVoid(data)) {
            return INVALID;
        }
        int segmentStart = data.position();
        if (readVint(data, true, 4) != SEGMENT) {
            return INVALID;
        }
        long size = readVint(data, false, 8);
        int end = size == UNKNOWN_SIZE ? data.limit() : elementEnd(data, size);
        if (end < 0) {
            return INVALID;
        }
        var segment = data.slice(data.position(), end - data.position());
        data.position(end);
        if (!skipRootVoid(data) || data.hasRemaining()) {
            return INVALID;
        }
        return new WebmHeader(countSegmentTracks(segment), headerEnd, segmentStart, end);
    }

    /** Segment 앞뒤에서 크기가 명시된 루트 Void만 건너뛴다. */
    private static boolean skipRootVoid(ByteBuffer data) {
        while (data.hasRemaining() && Byte.toUnsignedInt(data.get(data.position())) == VOID) {
            data.get();
            int end = elementEnd(data, readVint(data, false, 8));
            if (end < 0) {
                return false;
            }
            data.position(end);
        }
        return true;
    }

    /** EBML 헤더의 경계 안에서 유일한 WebM DocType을 읽는다. */
    private static boolean readWebmDocType(ByteBuffer data) {
        if (readVint(data, true, 4) != EBML) {
            return false;
        }
        int end = elementEnd(data, readVint(data, false, 8));
        if (end < 0) {
            return false;
        }
        var header = data.slice(data.position(), end - data.position());
        data.position(end);
        boolean webm = false;
        while (header.hasRemaining()) {
            long id = readVint(header, true, 4);
            int fieldEnd = elementEnd(header, readVint(header, false, 8));
            if (id < 0 || fieldEnd < 0) {
                return false;
            }
            if (id == DOC_TYPE) {
                if (webm || !matchesPaddedString(header, fieldEnd, WEBM_DOC_TYPE)) {
                    return false;
                }
                webm = true;
            }
            header.position(fieldEnd);
        }
        return webm;
    }

    /** Segment 전체의 요소 경계를 따라 유일한 Tracks 선언을 확인한다. */
    private static int countSegmentTracks(ByteBuffer data) {
        int tracks = 0;
        while (data.hasRemaining()) {
            long id = readVint(data, true, 4);
            long size = readVint(data, false, 8);
            if (id == CLUSTER && size == UNKNOWN_SIZE) {
                if (!skipOpenCluster(data)) {
                    return 0;
                }
                continue;
            }
            int end = elementEnd(data, size);
            if (id < 0 || end < 0 || id == EBML || id == SEGMENT) {
                return 0;
            }
            if (id == TRACKS) {
                if (tracks > 0) {
                    return 0;
                }
                tracks = countTrackEntries(data.slice(data.position(), end - data.position()));
                if (tracks == 0) {
                    return 0;
                }
            }
            data.position(end);
        }
        return tracks;
    }

    /** 길이 미지정 Cluster는 페이로드 경계를 따라 다음 상위 요소 직전까지 건너뛴다. */
    private static boolean skipOpenCluster(ByteBuffer data) {
        while (data.hasRemaining()) {
            int start = data.position();
            long id = readVint(data, true, 4);
            if (id < 0) {
                return false;
            }
            switch ((int) id) {
                case EBML, SEGMENT, SEEK_HEAD, INFO, TRACKS, CLUSTER, CUES, ATTACHMENTS, CHAPTERS, TAGS -> {
                    data.position(start);
                    return true;
                }
                default -> {
                    int end = elementEnd(data, readVint(data, false, 8));
                    if (end < 0) {
                        return false;
                    }
                    data.position(end);
                }
            }
        }
        return true;
    }

    /** Tracks의 직접 자식인 TrackEntry를 모두 검증한다. */
    private static int countTrackEntries(ByteBuffer data) {
        int tracks = 0;
        while (data.hasRemaining()) {
            long id = readVint(data, true, 4);
            int end = elementEnd(data, readVint(data, false, 8));
            if (id < 0 || end < 0) {
                return 0;
            }
            if (id == TRACK_ENTRY) {
                if (!isOpusTrack(data.slice(data.position(), end - data.position()))) {
                    return 0;
                }
                tracks++;
            }
            data.position(end);
        }
        return tracks;
    }

    /** 각 트랙에 오디오 종류와 Opus 코덱이 중복 없이 선언됐는지 확인한다. */
    private static boolean isOpusTrack(ByteBuffer entry) {
        boolean audio = false;
        boolean opus = false;
        while (entry.hasRemaining()) {
            long id = readVint(entry, true, 4);
            int end = elementEnd(entry, readVint(entry, false, 8));
            if (id < 0 || end < 0) {
                return false;
            }
            if (id == TRACK_TYPE) {
                if (audio || !isAudioType(entry, end)) {
                    return false;
                }
                audio = true;
            }
            if (id == CODEC_ID) {
                if (opus || !matchesPaddedString(entry, end, OPUS_CODEC)) {
                    return false;
                }
                opus = true;
            }
            entry.position(end);
        }
        return audio && opus;
    }

    /** EBML 부호 없는 정수의 길이를 확인한 뒤 오디오 트랙 값과 대조한다. */
    private static boolean isAudioType(ByteBuffer data, int end) {
        int size = end - data.position();
        if (size < 1 || size > Long.BYTES) {
            return false;
        }
        long value = 0;
        while (data.position() < end) {
            value = (value << 8) | Byte.toUnsignedInt(data.get());
        }
        return value == AUDIO_TRACK;
    }

    /** DocType과 CodecID에서 정확한 ASCII 값 뒤의 0 패딩만 허용한다. */
    private static boolean matchesPaddedString(ByteBuffer data, int end, byte[] value) {
        if (end - data.position() < value.length) {
            return false;
        }
        for (byte expected : value) {
            if (data.get() != expected) {
                return false;
            }
        }
        while (data.position() < end) {
            if (data.get() != 0) {
                return false;
            }
        }
        return true;
    }

    /** 알려진 길이가 현재 부모 경계를 벗어나면 실패를 반환한다. */
    private static int elementEnd(ByteBuffer data, long size) {
        return size >= 0 && size <= data.remaining() ? data.position() + (int) size : -1;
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
            return UNKNOWN_SIZE;
        }
        return value;
    }
}
