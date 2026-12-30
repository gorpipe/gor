package org.gorpipe.gornew.api;

/**
 * Writes a number as decimal bytes.
 *
 * {@code Long.toString} would allocate a String for a value on its way to an output stream that
 * only wants the digits. Twenty bytes covers any long, sign included; doubles are spelled as
 * {@link Double#toString(double)} spells them.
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

    /** The most bytes {@link #write(double, byte[], int)} writes: Double.toString's longest. */
    public static final int MAX_DOUBLE_BYTES = 26;

    /** Powers of ten that a double holds exactly. */
    /** The most decimals {@link #write(double, byte[], int)} finds without Double.toString. */
    private static final int FAST_DECIMALS = 6;
    private static final double[] POW10 = {1e0, 1e1, 1e2, 1e3, 1e4, 1e5, 1e6, 1e7, 1e8, 1e9,
            1e10, 1e11, 1e12, 1e13, 1e14, 1e15, 1e16};
    private static final long[] LPOW10 = {1L, 10L, 100L, 1_000L, 10_000L, 100_000L, 1_000_000L,
            10_000_000L, 100_000_000L, 1_000_000_000L, 10_000_000_000L, 100_000_000_000L,
            1_000_000_000_000L, 10_000_000_000_000L, 100_000_000_000_000L,
            1_000_000_000_000_000L, 10_000_000_000_000_000L};

    /**
     * Writes {@code value} at {@code at} exactly as {@link Double#toString(double)} spells it,
     * returning how many bytes it took — at most {@link #MAX_DOUBLE_BYTES}.
     *
     * Double.toString makes a String for every value, and on its way to an output stream that
     * String is then encoded again. Most values a genomic file holds are short decimals between
     * a thousandth and ten million, which Double.toString writes without an exponent as the
     * fewest digits that read back as the same double. Those are found here directly: for k
     * decimals, from none upward, the integers nearest {@code value * 10^k} are tried, and the
     * first k at which one of them divided by 10^k is the value again gives the digits.
     * Dividing an integer below 2^53 by an exact power of ten rounds correctly, so that test is
     * exact, and the nearest integers include every candidate, since the product is off by far
     * less than one. When two candidates of the same length both read back — Double.toString
     * then picks the nearer — and for anything outside that range, Double.toString is asked.
     *
     * Only up to {@link #FAST_DECIMALS} decimals are tried that way. A value with more — one
     * computed rather than read, which needs fifteen or more digits — is told apart with one
     * multiplication, as one whose millionfold is not near a whole number, and goes straight to
     * Double.toString, which is quicker for it than trying every length first.
     */
    public static int write(double value, byte[] dst, int at) {
        double abs = Math.abs(value);
        if (abs >= 1e-3 && abs < 1e7) {
            double scaled6 = abs * 1e6;
            if (Math.abs(scaled6 - Math.rint(scaled6)) > Math.max(1e-6, scaled6 * 1e-15)) {
                return writeSlow(value, dst, at);
            }
            for (int k = 0; k <= FAST_DECIMALS; k++) {
                double scaled = abs * POW10[k];
                // Below 2^52, so that n + 1 still converts to a double exactly.
                if (scaled >= 0x1p52) break;
                long n = Math.round(scaled);
                long hit = -1;
                for (long c = n - 1; c <= n + 1; c++) {
                    if (c > 0 && c / POW10[k] == abs) {
                        if (hit >= 0) return writeSlow(value, dst, at);
                        hit = c;
                    }
                }
                if (hit >= 0) return writeDecimal(value < 0, hit, k, dst, at);
            }
        }
        return writeSlow(value, dst, at);
    }

    /** {@code digits / 10^k} with at least one digit after the point, as Double.toString has. */
    private static int writeDecimal(boolean negative, long digits, int k, byte[] dst, int at) {
        int p = at;
        if (negative) dst[p++] = '-';
        long whole = digits / LPOW10[k];
        long frac = digits - whole * LPOW10[k];
        p += write(whole, dst, p);
        dst[p++] = '.';
        if (k == 0) {
            dst[p++] = '0';
            return p - at;
        }
        for (int i = k - 1; i >= 0; i--) {
            dst[p + i] = (byte) ('0' + (frac % 10));
            frac /= 10;
        }
        return p + k - at;
    }

    @SuppressWarnings("deprecation") // the ASCII copy is what is wanted: Double.toString is ASCII
    private static int writeSlow(double value, byte[] dst, int at) {
        String s = Double.toString(value);
        int n = s.length();
        s.getBytes(0, n, dst, at);
        return n;
    }

    private static void reverse(byte[] dst, int from, int to) {
        for (int i = from, j = to - 1; i < j; i++, j--) {
            byte t = dst[i];
            dst[i] = dst[j];
            dst[j] = t;
        }
    }
}
