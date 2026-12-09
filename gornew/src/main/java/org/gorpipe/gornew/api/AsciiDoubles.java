package org.gorpipe.gornew.api;

import java.nio.charset.StandardCharsets;

/**
 * A double parsed straight from the bytes of a text cell, giving exactly what
 * {@link Double#parseDouble} gives.
 *
 * The JDK parses doubles only from a String, so reading a decimal column held as text meant a
 * String and the parser's own buffers per cell — most of what a scan of a wide file allocated.
 * Almost every decimal in genomic data is a plain {@code [-]digits[.digits]} with few digits, and
 * for those the value can be had exactly without the JDK: the digits as a whole number are exact
 * as a double while they stay below 2^53, a power of ten is exact up to 10^22, and IEEE division
 * of two exact values rounds correctly — so {@code digits / 10^fraction} is the correctly rounded
 * value the JDK would produce (Clinger's fast path). Anything else — an exponent, more digits,
 * NaN, a stray character — goes to the JDK.
 */
public final class AsciiDoubles {

    private AsciiDoubles() {}

    private static final long EXACT = 1L << 53;

    private static final double[] POW10 = {
            1e0, 1e1, 1e2, 1e3, 1e4, 1e5, 1e6, 1e7, 1e8, 1e9, 1e10, 1e11,
            1e12, 1e13, 1e14, 1e15, 1e16, 1e17, 1e18, 1e19, 1e20, 1e21, 1e22};

    /** The double {@code [from, to)} of {@code b} spells, as {@link Double#parseDouble} reads it. */
    public static double parse(byte[] b, int from, int to) {
        int p = from;
        boolean negative = false;
        if (p < to && (b[p] == '-' || b[p] == '+')) {
            negative = b[p] == '-';
            p++;
        }
        long mantissa = 0;
        int digits = 0;
        int fraction = -1;
        for (; p < to; p++) {
            int c = b[p];
            if (c == '.') {
                if (fraction >= 0) return slow(b, from, to);
                fraction = 0;
                continue;
            }
            int d = c - '0';
            if (d < 0 || d > 9) return slow(b, from, to);
            // 18 digits cannot overflow a long; beyond that the value is not exact anyway.
            if (++digits > 18) return slow(b, from, to);
            mantissa = mantissa * 10 + d;
            if (fraction >= 0) fraction++;
        }
        if (digits == 0) return slow(b, from, to);
        if (fraction < 0) fraction = 0;
        if (mantissa > EXACT || fraction >= POW10.length) return slow(b, from, to);
        double v = fraction == 0 ? (double) mantissa : (double) mantissa / POW10[fraction];
        return negative ? -v : v;
    }

    private static double slow(byte[] b, int from, int to) {
        return Double.parseDouble(new String(b, from, to - from, StandardCharsets.UTF_8));
    }

    /**
     * A cell as the number old gorpipe reads from it with {@code colAsDouble}, or NaN where it reads
     * none: the column's own number when it has one; otherwise its text, as
     * {@link #asOldGorpipe(String)} reads it. A NaN the column holds is NaN too.
     */
    public static double asOldGorpipe(ColumnVector v, int r) {
        try {
            return v.getDouble(r);
        } catch (RuntimeException notANumber) {
            return asOldGorpipe(v.getString(r));
        }
    }

    /**
     * Text as the number old gorpipe's {@code colAsDouble} reads from it, or NaN where it reads
     * none: spaces around it dropped, text starting with inf, -inf or nan (case ignored) infinite
     * or not a number, otherwise what {@link Double#parseDouble} reads, and anything else NaN.
     */
    public static double asOldGorpipe(String text) {
        if (text == null) return Double.NaN;
        int start = 0;
        int stop = text.length();
        while (start < stop && text.charAt(start) == ' ') start++;
        while (stop > start && text.charAt(stop - 1) == ' ') stop--;
        if (stop == start) return Double.NaN;
        String t = text.substring(start, stop);
        if (t.regionMatches(true, 0, "inf", 0, 3)) return Double.POSITIVE_INFINITY;
        if (t.regionMatches(true, 0, "nan", 0, 3)) return Double.NaN;
        if (t.regionMatches(true, 0, "-inf", 0, 4)) return Double.NEGATIVE_INFINITY;
        try {
            return Double.parseDouble(t);
        } catch (NumberFormatException notANumber) {
            return Double.NaN;
        }
    }
}
