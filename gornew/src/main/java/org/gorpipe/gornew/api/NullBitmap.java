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

    public boolean anyNull() {
        for (long b : bits) if (b != 0) return true;
        return false;
    }
}
