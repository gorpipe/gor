package org.gorpipe.gornew.api;

/**
 * UTF-8 in and out of a byte array, for columns that keep their values as the text they were read
 * as.
 *
 * The same conversion exists over an Arrow buffer, in the arrow package. Neither can serve the
 * other without either dragging Arrow's types into this package or paying an indirection per byte,
 * so the validation is written twice against two containers — and the tests hold both to the same
 * oracle, which is what keeps them honest.
 */
public final class Utf8Bytes {

    private static final char REPLACEMENT = '�';

    private Utf8Bytes() {}

    /** An upper bound on the bytes {@code chars} characters encode to. */
    public static int maxEncodedLength(int chars) {
        return chars * 3;
    }

    /**
     * Encodes {@code [from, to)} of {@code src} into {@code dst} at {@code at}, returning the byte
     * count. An unpaired surrogate encodes as {@code '?'}, as {@code String.getBytes} does.
     */
    public static int encode(CharSequence src, int from, int to, byte[] dst, int at) {
        int out = at;
        for (int i = from; i < to; i++) {
            char c = src.charAt(i);
            if (c < 0x80) {
                dst[out++] = (byte) c;
            } else if (c < 0x800) {
                dst[out++] = (byte) (0xc0 | (c >> 6));
                dst[out++] = (byte) (0x80 | (c & 0x3f));
            } else if (Character.isHighSurrogate(c) && i + 1 < to
                    && Character.isLowSurrogate(src.charAt(i + 1))) {
                int cp = Character.toCodePoint(c, src.charAt(i + 1));
                i++;
                dst[out++] = (byte) (0xf0 | (cp >> 18));
                dst[out++] = (byte) (0x80 | ((cp >> 12) & 0x3f));
                dst[out++] = (byte) (0x80 | ((cp >> 6) & 0x3f));
                dst[out++] = (byte) (0x80 | (cp & 0x3f));
            } else if (Character.isSurrogate(c)) {
                dst[out++] = (byte) '?';
            } else {
                dst[out++] = (byte) (0xe0 | (c >> 12));
                dst[out++] = (byte) (0x80 | ((c >> 6) & 0x3f));
                dst[out++] = (byte) (0x80 | (c & 0x3f));
            }
        }
        return out - at;
    }

    /** Whether every byte in the range is ASCII, which is the case worth a fast path. */
    public static boolean isAscii(byte[] src, int from, int to) {
        for (int i = from; i < to; i++) {
            if (src[i] < 0) return false;
        }
        return true;
    }

    /** Appends the characters of {@code [from, to)} to {@code sb}. */
    public static void append(byte[] src, int from, int to, StringBuilder sb) {
        int i = from;
        while (i < to) {
            long step = step(src, i, to);
            sb.appendCodePoint(codePoint(step));
            i += bytes(step);
        }
    }

    /** Appends the characters that fall in the character range {@code [fromChar, toChar)}. */
    public static void appendRange(byte[] src, int from, int to, int fromChar, int toChar,
                                   StringBuilder sb) {
        int index = 0;
        int i = from;
        while (i < to && index < toChar) {
            long step = step(src, i, to);
            int cp = codePoint(step);
            if (cp <= 0xffff) {
                if (index >= fromChar) sb.append((char) cp);
                index++;
            } else {
                if (index >= fromChar && index < toChar) sb.append(Character.highSurrogate(cp));
                index++;
                if (index >= fromChar && index < toChar) sb.append(Character.lowSurrogate(cp));
                index++;
            }
            i += bytes(step);
        }
    }

    /** How many characters the bytes in {@code [from, to)} decode to. */
    public static int charLength(byte[] src, int from, int to) {
        int chars = 0;
        int i = from;
        while (i < to) {
            long step = step(src, i, to);
            chars += Character.charCount(codePoint(step));
            i += bytes(step);
        }
        return chars;
    }

    /**
     * Validates and reads the sequence at {@code i}: the only place that decides what the bytes
     * mean, so counting characters and producing them cannot disagree. A malformed byte yields one
     * replacement character and advances one byte.
     */
    private static long step(byte[] src, int i, int to) {
        int b = src[i] & 0xff;
        if (b < 0x80) return pack(1, b);
        int remaining = to - i;
        if (b >= 0xc2 && b < 0xe0 && remaining >= 2) {
            int b1 = src[i + 1] & 0xff;
            if (isContinuation(b1)) return pack(2, ((b & 0x1f) << 6) | (b1 & 0x3f));
        } else if (b >= 0xe0 && b < 0xf0 && remaining >= 3) {
            int b1 = src[i + 1] & 0xff;
            int b2 = src[i + 2] & 0xff;
            if (isContinuation(b1) && isContinuation(b2)) {
                int cp = ((b & 0x0f) << 12) | ((b1 & 0x3f) << 6) | (b2 & 0x3f);
                if (cp >= 0x800 && !Character.isSurrogate((char) cp)) return pack(3, cp);
            }
        } else if (b >= 0xf0 && b < 0xf5 && remaining >= 4) {
            int b1 = src[i + 1] & 0xff;
            int b2 = src[i + 2] & 0xff;
            int b3 = src[i + 3] & 0xff;
            if (isContinuation(b1) && isContinuation(b2) && isContinuation(b3)) {
                int cp = ((b & 0x07) << 18) | ((b1 & 0x3f) << 12)
                        | ((b2 & 0x3f) << 6) | (b3 & 0x3f);
                if (cp >= 0x10000 && cp <= Character.MAX_CODE_POINT) return pack(4, cp);
            }
        }
        return pack(1, REPLACEMENT);
    }

    private static long pack(int bytes, int codePoint) {
        return ((long) bytes << 32) | codePoint;
    }

    private static int bytes(long step) {
        return (int) (step >>> 32);
    }

    private static int codePoint(long step) {
        return (int) step;
    }

    private static boolean isContinuation(int b) {
        return (b & 0xc0) == 0x80;
    }
}
