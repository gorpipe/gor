package org.gorpipe.gornew.api;

/**
 * Writes an integer as decimal bytes.
 *
 * {@code Long.toString} would allocate a String for a value on its way to an output stream that
 * only wants the digits. Twenty bytes covers any long, sign included.
 */
public final class Digits {

    private Digits() {}

    /** Writes {@code value} at {@code at}, returning how many bytes it took. */
    public static int write(long value, byte[] dst, int at) {
        if (value == 0) {
            dst[at] = '0';
            return 1;
        }
        int p = at;
        if (value < 0) {
            dst[p++] = '-';
            // Negated after the sign so that Long.MIN_VALUE does not overflow.
            long v = value;
            int start = p;
            while (v != 0) {
                dst[p++] = (byte) ('0' - (v % 10));
                v /= 10;
            }
            reverse(dst, start, p);
            return p - at;
        }
        long v = value;
        int start = p;
        while (v != 0) {
            dst[p++] = (byte) ('0' + (v % 10));
            v /= 10;
        }
        reverse(dst, start, p);
        return p - at;
    }

    private static void reverse(byte[] dst, int from, int to) {
        for (int i = from, j = to - 1; i < j; i++, j--) {
            byte t = dst[i];
            dst[i] = dst[j];
            dst[j] = t;
        }
    }
}
