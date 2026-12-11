package org.gorpipe.gornew.sources;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.Arrays;

/**
 * Reading tab-separated text as bytes and parsing rows where they lie.
 *
 * {@code Files.newBufferedReader} runs every byte of a file through a UTF-8 decoder and hands back
 * a String per line, so a scan pays a decode and an allocation per row before any field is looked
 * at. These pieces avoid both: bytes are read in blocks and fields are located by offset in that
 * buffer, so a column the projection skips is never touched and a field that is kept is handed to
 * the row model as the bytes it already is — both models store text as UTF-8, so decoding a line
 * only to encode its fields again would be a round trip that changes nothing.
 *
 * Shared by the plain-text and the GORZ readers, which differ only in where the bytes come from.
 */
public final class BlockText {

    private BlockText() {}

    /**
     * Records where each of the first {@code expected} fields begins and ends, returning how many
     * were found.
     *
     * Bounds rather than substrings: an integer field is parsed where it lies, and a ragged row
     * simply yields fewer fields, which the caller reads as nulls — it must not throw mid-scan.
     */
    /**
     * Records where each of the first {@code expected} fields begins and ends, returning how many
     * were found.
     *
     * Bounds rather than substrings: a field is parsed where it lies, and a ragged row simply
     * yields fewer fields, which the caller reads as nulls — it must not throw mid-scan. A tab is
     * one byte in UTF-8 and that byte cannot occur inside a multi-byte character, so splitting on
     * bytes finds exactly the fields splitting on characters would.
     */
    public static int splitOffsets(byte[] line, int from, int len, int expected, int[] starts, int[] ends) {
        int end = from + len;
        int at = from;
        int c = 0;
        while (c < expected && at <= end) {
            int to = at;
            while (to < end && line[to] != '\t') to++;
            starts[c] = at;
            ends[c] = to;
            at = to + 1;
            c++;
        }
        return c;
    }

    /**
     * Whether {@code [from, to)} of {@code b} is well-formed UTF-8, as the JDK's decoder judges
     * it: no stray continuation byte, no overlong form, no surrogate, nothing past U+10FFFF, and
     * no sequence cut short.
     */
    public static boolean wellFormedUtf8(byte[] b, int from, int to) {
        int i = from;
        while (i < to) {
            int c = b[i] & 0xff;
            if (c < 0x80) {
                i++;
                continue;
            }
            int more;
            if (c >= 0xC2 && c <= 0xDF) more = 1;
            else if (c >= 0xE0 && c <= 0xEF) more = 2;
            else if (c >= 0xF0 && c <= 0xF4) more = 3;
            else return false;
            if (i + more >= to) return false;
            int c1 = b[i + 1] & 0xff;
            if (c == 0xE0 && c1 < 0xA0 || c == 0xED && c1 > 0x9F
                    || c == 0xF0 && c1 < 0x90 || c == 0xF4 && c1 > 0x8F) {
                return false;
            }
            for (int k = 1; k <= more; k++) {
                if ((b[i + k] & 0xC0) != 0x80) return false;
            }
            i += more + 1;
        }
        return true;
    }

    /**
     * {@code [from, to)} as old gorpipe reads text that is not well-formed UTF-8: decoded with the
     * JDK's decoder, each malformed sequence becoming U+FFFD, and encoded again.
     */
    public static byte[] repairedUtf8(byte[] b, int from, int to) {
        return new String(b, from, to - from, java.nio.charset.StandardCharsets.UTF_8)
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    /**
     * The block {@code [0, len)} of {@code b} itself when it is well-formed UTF-8, which is checked
     * first for any byte outside ASCII; otherwise a repaired copy, as {@link #repairedUtf8}.
     */
    public static byte[] wellFormedBlock(byte[] b, int len) {
        int i = 0;
        while (i < len && b[i] >= 0) i++;
        if (i == len || wellFormedUtf8(b, i, len)) return b;
        return repairedUtf8(b, 0, len);
    }

    private static int capacityFor(int len) {
        return Math.max(1024, Integer.highestOneBit(len) * 2);
    }

    /**
     * Hands out newline-terminated lines as slices of its own buffer.
     *
     * The caller gets offsets into the buffer rather than a copy, and — since the buffer belongs to
     * this reader and the slice is consumed before the next line is read — a decompressor is
     * allowed to rewrite that region in place.
     */
    public static final class ByteLines {

        private final InputStream in;
        private byte[] buf;
        private int pos;
        private int limit;
        private int lineStart;
        private boolean eof;
        /** Whether a line that is not well-formed UTF-8 is handed out repaired, as old gorpipe reads it. */
        private final boolean text;
        /** The last line, repaired, when it needed to be; null when it is in {@link #buf}. */
        private byte[] repaired;

        public ByteLines(InputStream in, int initialCapacity) {
            this(in, initialCapacity, false);
        }

        /**
         * @param text whether the lines are text to be read as old gorpipe reads it — each
         *             sequence that is not UTF-8 becoming U+FFFD — rather than bytes handed out
         *             as they are, as a GORZ file's compressed lines and gornew's own spill files
         *             are
         */
        public ByteLines(InputStream in, int initialCapacity, boolean text) {
            this.in = in;
            this.buf = new byte[initialCapacity];
            this.text = text;
        }

        public byte[] buffer() {
            return repaired != null ? repaired : buf;
        }

        public int offset() {
            return repaired != null ? 0 : lineStart;
        }

        /**
         * The length of the next line, or -1 at end of input. A carriage return before the line's
         * end is not part of it, as old gorpipe reads a line.
         */
        public int next() {
            repaired = null;
            while (true) {
                // Whether the line has a byte outside ASCII, found on the way to its end.
                int high = 0;
                for (int i = pos; i < limit; i++) {
                    byte x = buf[i];
                    if (x == '\n') {
                        lineStart = pos;
                        int len = i - pos;
                        pos = i + 1;
                        return checked(withoutCr(len), high);
                    }
                    high |= x;
                }
                if (eof) {
                    if (pos >= limit) return -1;
                    lineStart = pos;
                    int len = limit - pos;
                    pos = limit;
                    return checked(withoutCr(len), high);
                }
                fill();
            }
        }

        private int checked(int len, int high) {
            if (!text || high >= 0 || wellFormedUtf8(buf, lineStart, lineStart + len)) return len;
            repaired = repairedUtf8(buf, lineStart, lineStart + len);
            return repaired.length;
        }

        private int withoutCr(int len) {
            return len > 0 && buf[lineStart + len - 1] == '\r' ? len - 1 : len;
        }

        private void fill() {
            if (pos > 0) {
                System.arraycopy(buf, pos, buf, 0, limit - pos);
                limit -= pos;
                pos = 0;
            }
            if (limit == buf.length) {
                buf = Arrays.copyOf(buf, buf.length * 2);
            }
            try {
                int read = in.read(buf, limit, buf.length - limit);
                if (read < 0) eof = true;
                else limit += read;
            } catch (IOException e) {
                throw new UncheckedIOException("Failed to read text block", e);
            }
        }
    }

}
