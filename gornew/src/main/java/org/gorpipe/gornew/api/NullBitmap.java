package org.gorpipe.gornew.api;

import java.util.Arrays;

public final class NullBitmap {
    private final long[] bits;
    private final int size;

    public NullBitmap(int size) {
        this.size = size;
        this.bits = new long[(size + 63) >>> 6];
    }

    public int size() {
        return size;
    }

    public boolean isNull(int i) {
        return (bits[i >>> 6] & (1L << (i & 63))) != 0;
    }

    public void setNull(int i) {
        bits[i >>> 6] |= 1L << (i & 63);
    }

    public void clear() {
        Arrays.fill(bits, 0L);
    }

    /**
     * How many rows in {@code [from, to)} are null, counted a word at a time.
     *
     * Sixty-four rows per instruction rather than one branch per row, which is what the heap
     * model's count kernel is built on.
     */
    public int countNulls(int from, int to) {
        if (from >= to) return 0;
        int count = 0;
        int firstWord = from >>> 6;
        int lastWord = (to - 1) >>> 6;
        for (int w = firstWord; w <= lastWord; w++) {
            long word = bits[w];
            if (word == 0) continue;
            if (w == firstWord) word &= -1L << (from & 63);
            if (w == lastWord) {
                int endBit = (to - 1) & 63;
                word &= endBit == 63 ? -1L : ((1L << (endBit + 1)) - 1);
            }
            count += Long.bitCount(word);
        }
        return count;
    }

    public boolean anyNull() {
        for (long b : bits) if (b != 0) return true;
        return false;
    }
}
