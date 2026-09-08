package org.gorpipe.gornew.sources;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Reading tab-separated text as bytes, decoding it once, and parsing rows where they lie.
 *
 * {@code Files.newBufferedReader} runs every byte of a file through a UTF-8 decoder and hands back
 * a String per line, so a scan pays a decode and an allocation per row before any field is looked
 * at. These pieces avoid both: bytes are read in blocks, decoded in one pass — widened directly
 * when the block is ASCII, which genomic text is — and fields are located by offset in the decoded
 * buffer, so a column the projection skips is never touched.
 *
 * Shared by the plain-text and the GORZ readers, which differ only in where the bytes come from.
 */
final class BlockText {

    private BlockText() {}

    /**
     * Decodes UTF-8 into a char array without going through a String.
     *
     * Non-ASCII text used to fall back to {@code new String(bytes, UTF_8)} and then copy the
     * characters out, which allocated a String and its array for every line that had so much as
     * one accented character — worse than the BufferedReader this replaced. A decoder is stateful,
     * so each reader keeps its own.
     */
    static final class Utf8Decoder {
        private final java.nio.charset.CharsetDecoder decoder =
                StandardCharsets.UTF_8.newDecoder()
                        .onMalformedInput(java.nio.charset.CodingErrorAction.REPLACE)
                        .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPLACE);

        /**
         * Decodes {@code len} bytes into {@code into}, growing it if needed, and returns the array
         * used with the character count in {@code outLength}.
         */
        char[] decode(byte[] src, int from, int len, char[] into, int[] outLength) {
            char[] chars = into.length < len ? new char[capacityFor(len)] : into;
            int i = 0;
            for (; i < len; i++) {
                byte b = src[from + i];
                if (b < 0) break;
                chars[i] = (char) b;
            }
            if (i == len) {
                outLength[0] = len;
                return chars;
            }
            // Past the ASCII prefix, hand the rest to the decoder. A UTF-8 sequence never starts
            // with an ASCII byte, so the prefix is a safe place to split.
            java.nio.ByteBuffer in = java.nio.ByteBuffer.wrap(src, from + i, len - i);
            while (true) {
                java.nio.CharBuffer out = java.nio.CharBuffer.wrap(chars, i, chars.length - i);
                decoder.reset();
                java.nio.charset.CoderResult result = decoder.decode(in, out, true);
                if (result.isOverflow()) {
                    chars = java.util.Arrays.copyOf(chars, chars.length * 2);
                    in.position(from + i);
                    continue;
                }
                decoder.flush(out);
                outLength[0] = out.position();
                return chars;
            }
        }
    }

    /**
     * Records where each of the first {@code expected} fields begins and ends, returning how many
     * were found.
     *
     * Bounds rather than substrings: an integer field is parsed where it lies, and a ragged row
     * simply yields fewer fields, which the caller reads as nulls — it must not throw mid-scan.
     */
    static int splitOffsets(CharSequence line, int expected, int[] starts, int[] ends) {
        int len = line.length();
        int from = 0;
        int c = 0;
        while (c < expected && from <= len) {
            int to = from;
            while (to < len && line.charAt(to) != '\t') to++;
            starts[c] = from;
            ends[c] = to;
            from = to + 1;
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
    static final class ByteLines {

        private final InputStream in;
        private byte[] buf;
        private int pos;
        private int limit;
        private int lineStart;
        private boolean eof;

        ByteLines(InputStream in, int initialCapacity) {
            this.in = in;
            this.buf = new byte[initialCapacity];
        }

        byte[] buffer() {
            return buf;
        }

        int offset() {
            return lineStart;
        }

        /** The length of the next line, or -1 at end of input. */
        int next() {
            while (true) {
                for (int i = pos; i < limit; i++) {
                    if (buf[i] == '\n') {
                        lineStart = pos;
                        int len = i - pos;
                        pos = i + 1;
                        return len;
                    }
                }
                if (eof) {
                    if (pos >= limit) return -1;
                    lineStart = pos;
                    int len = limit - pos;
                    pos = limit;
                    return len;
                }
                fill();
            }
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
