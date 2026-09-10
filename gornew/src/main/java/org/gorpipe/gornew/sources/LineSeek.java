package org.gorpipe.gornew.sources;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;

/**
 * Finds where in a sorted text file a genomic range begins, by bisection.
 *
 * A range over a plain .gor file used to be a full read with the rows outside the range thrown
 * away, so a dozen lookups read the file a dozen times. The file is ordered, so the start of a
 * range can be found in a handful of reads instead.
 *
 * <h2>The order it relies on</h2>
 * A .gor file is ordered by chromosome name as text, then by position — that is what the format
 * is, and it is the same order old gorpipe's own seek bisects on. A file not in that order is not
 * a valid .gor file, and both engines answer lookups into one with rows missing rather than an
 * error.
 */
final class LineSeek {

    private LineSeek() {}

    /** How much is read around a candidate offset to find a line and its key. */
    private static final int PROBE = 8 * 1024;

    /**
     * The offset of the first line at or after {@code from} whose key is not before
     * {@code (chrom, pos)}, or the file size when every line is before it.
     */
    static long firstAtOrAfter(FileChannel channel, long from, String chrom, int pos) {
        try {
            long lo = from;
            long hi = channel.size();
            byte[] target = chrom.getBytes(StandardCharsets.UTF_8);
            while (lo < hi) {
                long mid = lo + (hi - lo) / 2;
                long lineStart = lineStartAtOrAfter(channel, mid, hi);
                if (lineStart >= hi) {
                    // No line begins in the upper half; the answer is in the lower one.
                    hi = mid;
                    continue;
                }
                long[] keyAndEnd = readKey(channel, lineStart, hi);
                if (keyAndEnd == null) {
                    hi = mid;
                    continue;
                }
                if (before(channel, lineStart, target, pos)) {
                    lo = keyAndEnd[1];
                } else {
                    hi = lineStart;
                }
            }
            return lo;
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to seek in the file", e);
        }
    }

    /** The offset just past the next newline at or after {@code at}, or {@code limit}. */
    private static long lineStartAtOrAfter(FileChannel channel, long at, long limit)
            throws IOException {
        if (at == 0) return 0;
        long p = at;
        ByteBuffer buffer = ByteBuffer.allocate(PROBE);
        while (p < limit) {
            buffer.clear();
            int read = channel.read(buffer, p);
            if (read <= 0) return limit;
            for (int i = 0; i < read; i++) {
                if (buffer.get(i) == '\n') return p + i + 1;
            }
            p += read;
        }
        return limit;
    }

    /**
     * The line's key bounds: {@code [0]} is unused, {@code [1]} is the offset of the next line.
     * Null when no complete line starts here.
     */
    private static long[] readKey(FileChannel channel, long lineStart, long limit)
            throws IOException {
        ByteBuffer buffer = ByteBuffer.allocate(PROBE);
        int read = channel.read(buffer, lineStart);
        if (read <= 0) return null;
        for (int i = 0; i < read; i++) {
            if (buffer.get(i) == '\n') return new long[]{lineStart, lineStart + i + 1};
        }
        // A line longer than the probe: treat the rest of the file as one line.
        return new long[]{lineStart, Math.min(limit, lineStart + read)};
    }

    /** Whether the line at {@code lineStart} sorts before {@code (chrom, pos)}. */
    private static boolean before(FileChannel channel, long lineStart, byte[] chrom, int pos)
            throws IOException {
        ByteBuffer buffer = ByteBuffer.allocate(PROBE);
        int read = channel.read(buffer, lineStart);
        if (read <= 0) return false;
        int i = 0;
        // Chromosome, compared as text, which is the order the file is expected to be in.
        int cmp = 0;
        int c = 0;
        while (i < read && buffer.get(i) != '\t' && buffer.get(i) != '\n') {
            int a = buffer.get(i) & 0xff;
            int b = c < chrom.length ? chrom[c] & 0xff : -1;
            if (cmp == 0 && a != b) cmp = b < 0 ? 1 : a - b;
            i++;
            c++;
        }
        if (cmp == 0 && c != chrom.length) cmp = c - chrom.length;
        if (cmp != 0) return cmp < 0;
        // Same chromosome: compare the position.
        i++;
        int value = 0;
        while (i < read && buffer.get(i) != '\t' && buffer.get(i) != '\n') {
            int digit = buffer.get(i) - '0';
            if (digit < 0 || digit > 9) break;
            value = value * 10 + digit;
            i++;
        }
        return value < pos;
    }
}
