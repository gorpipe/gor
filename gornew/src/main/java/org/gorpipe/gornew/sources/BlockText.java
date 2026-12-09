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

        public ByteLines(InputStream in, int initialCapacity) {
            this.in = in;
            this.buf = new byte[initialCapacity];
        }

        public byte[] buffer() {
            return buf;
        }

        public int offset() {
            return lineStart;
        }

        /**
         * The length of the next line, or -1 at end of input. A carriage return before the line's
         * end is not part of it, as old gorpipe reads a line.
         */
        public int next() {
            while (true) {
                for (int i = pos; i < limit; i++) {
                    if (buf[i] == '\n') {
                        lineStart = pos;
                        int len = i - pos;
                        pos = i + 1;
                        return withoutCr(len);
                    }
                }
                if (eof) {
                    if (pos >= limit) return -1;
                    lineStart = pos;
                    int len = limit - pos;
                    pos = limit;
                    return withoutCr(len);
                }
                fill();
            }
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
