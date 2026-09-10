package org.gorpipe.gornew.arrow;

import org.apache.arrow.memory.ArrowBuf;

/**
 * UTF-8 to and from characters, straight against an Arrow buffer.
 *
 * Arrow holds text as UTF-8 bytes and the engine works in characters, so something has to convert.
 * The JDK's way — {@code new String(bytes, UTF_8)} and {@code String.getBytes(UTF_8)} — needs a
 * byte array and a String for every value converted, and under the Arrow model that is every value
 * that a string function reads or writes. The ASCII case was already handled by widening bytes;
 * this is the rest of it, without the intermediates.
 *
 * <h2>Malformed input</h2>
 * Well-formed UTF-8 decodes exactly as the JDK decodes it, which is what the tests assert. A
 * malformed sequence becomes one replacement character per bad byte, where the JDK applies the
 * maximal-subpart rule and may emit a different number of them; the characters around it are
 * unaffected either way. Nothing gornew writes is malformed — it encodes what it decoded — so this
 * only arises for a file written by something else, and then it replaces rather than throws.
 *
 * An unpaired surrogate encodes as {@code '?'}, which is what {@code String.getBytes} does.
 */
final class Utf8 {

    private static final char REPLACEMENT = '�';

    private Utf8() {}

    /** How many characters the bytes in {@code [from, to)} decode to. */
    static int charLength(ArrowBuf buf, int from, int to) {
        int chars = 0;
        int i = from;
        while (i < to) {
            long step = step(buf, i, to);
            chars += Character.charCount(codePoint(step));
            i += bytes(step);
        }
        return chars;
    }

    /**
     * Decodes {@code [from, to)} into {@code dst} at {@code at}, returning how many characters
     * were written. {@code dst} must have room for {@code to - from} characters, which is always
     * enough since every character costs at least one byte.
     */
    static int decode(ArrowBuf buf, int from, int to, char[] dst, int at) {
        int out = at;
        int i = from;
        while (i < to) {
            long step = step(buf, i, to);
            int cp = codePoint(step);
            if (cp <= 0xffff) {
                dst[out++] = (char) cp;
            } else {
                dst[out++] = Character.highSurrogate(cp);
                dst[out++] = Character.lowSurrogate(cp);
            }
            i += bytes(step);
        }
        return out - at;
    }

    /** Appends every character of {@code [from, to)} to {@code sb}. */
    static void append(ArrowBuf buf, int from, int to, StringBuilder sb) {
        int i = from;
        while (i < to) {
            long step = step(buf, i, to);
            sb.appendCodePoint(codePoint(step));
            i += bytes(step);
        }
    }

    /**
     * Appends the characters of {@code [from, to)} that fall in the character range
     * {@code [fromChar, toChar)} to {@code sb}.
     *
     * Decoding is sequential, so reaching a character offset means decoding up to it; only the
     * wanted characters are appended. A range that cuts a surrogate pair in half appends the one
     * half, which is what {@code String.substring} does at the same offset.
     */
    static void appendRange(ArrowBuf buf, int from, int to, int fromChar, int toChar,
                            StringBuilder sb) {
        int index = 0;
        int i = from;
        while (i < to && index < toChar) {
            long step = step(buf, i, to);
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

    /**
     * Validates and reads the sequence at {@code i}: the only place that decides what the bytes
     * mean, so counting characters and producing them can never disagree.
     *
     * A malformed byte yields one replacement character and advances one byte.
     *
     * @return the byte count in the high bits and the code point in the low ones
     */
    private static long step(ArrowBuf buf, int i, int to) {
        int b = buf.getByte(i) & 0xff;
        if (b < 0x80) return pack(1, b);
        int remaining = to - i;
        if (b >= 0xc2 && b < 0xe0 && remaining >= 2) {
            int b1 = buf.getByte(i + 1) & 0xff;
            if (isContinuation(b1)) {
                return pack(2, ((b & 0x1f) << 6) | (b1 & 0x3f));
            }
        } else if (b >= 0xe0 && b < 0xf0 && remaining >= 3) {
            int b1 = buf.getByte(i + 1) & 0xff;
            int b2 = buf.getByte(i + 2) & 0xff;
            if (isContinuation(b1) && isContinuation(b2)) {
                int cp = ((b & 0x0f) << 12) | ((b1 & 0x3f) << 6) | (b2 & 0x3f);
                // An overlong form and a surrogate code point are both invalid UTF-8.
                if (cp >= 0x800 && !Character.isSurrogate((char) cp)) return pack(3, cp);
            }
        } else if (b >= 0xf0 && b < 0xf5 && remaining >= 4) {
            int b1 = buf.getByte(i + 1) & 0xff;
            int b2 = buf.getByte(i + 2) & 0xff;
            int b3 = buf.getByte(i + 3) & 0xff;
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

    /** An upper bound on the bytes {@code chars} characters encode to. */
    static int maxEncodedLength(int chars) {
        // Three bytes for anything in the basic plane; a surrogate pair is two characters and four
        // bytes, so three per character covers it.
        return chars * 3;
    }

    /**
     * Encodes {@code [from, to)} of {@code src} into {@code dst}, returning the byte count.
     * {@code dst} must have room for {@link #maxEncodedLength} of the range's length.
     */
    static int encode(CharSequence src, int from, int to, byte[] dst) {
        int out = 0;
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
                // Half of a pair with nothing to pair with, which is not encodable.
                dst[out++] = (byte) '?';
            } else {
                dst[out++] = (byte) (0xe0 | (c >> 12));
                dst[out++] = (byte) (0x80 | ((c >> 6) & 0x3f));
                dst[out++] = (byte) (0x80 | (c & 0x3f));
            }
        }
        return out;
    }
}
