package org.gorpipe.gornew.functions;

import org.junit.Test;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Locale;
import java.util.SplittableRandom;

import static org.junit.Assert.assertEquals;

/**
 * FORM's own writer of {@code %f} against what it stands in for: the digits of
 * {@link Double#toString(double)} rounded half up, on any Java, and {@link String#format} itself
 * where the two are the same algorithm, from Java 21 on.
 */
public class FormPlainTest {

    private static final int[] WIDTHS = {1, 4, 6, 8, 12, 25, -1, -6, -12};
    private static final int[] PRECISIONS = {0, 1, 2, 3, 6, 10};

    @Test
    public void writesWhatFormatWritesForAwkwardValues() {
        double[] values = {0.0, -0.0, 0.5, 1.5, 2.5, -0.5, -2.5, 0.05, 0.15, 0.25, 0.35, 0.125, 0.0005,
                -0.0004, 0.004999, 9.5, 99.95, 999.9995, 0.95, 9.999, 1e-7, 4.9e-324, Double.MIN_NORMAL,
                1e7, 1.2345678e7, 123456789.125, 1e21, 1e300, Double.MAX_VALUE, 1.0 / 3, 2.0 / 3, -1e-3,
                0.1 + 0.2, 1.005, 2.675, 1.45, 8.345, 33.335, 0.045};
        for (double d : values) {
            for (int w : WIDTHS) {
                for (int p : PRECISIONS) check(d, w, p);
            }
        }
    }

    @Test
    public void writesWhatFormatWritesForRandomValues() {
        SplittableRandom random = new SplittableRandom(42);
        for (int i = 0; i < 200_000; i++) {
            double d = switch (i % 4) {
                case 0 -> random.nextDouble(-1000, 1000);
                case 1 -> Math.round(random.nextDouble(-1e6, 1e6)) / 1000.0; // three decimals, ties at the next place down
                case 2 -> Double.longBitsToDouble(random.nextLong()); // anything, of any size
                default -> (random.nextInt(2000) - 1000) / 8.0 + 0.0625; // exact halves of the last places
            };
            if (!Double.isFinite(d)) continue;
            check(d, WIDTHS[i % WIDTHS.length], PRECISIONS[(i / 3) % PRECISIONS.length]);
        }
    }

    private static void check(double d, int w, int p) {
        String plain = FormFn.plain(d, w, p, new StringBuilder());
        String what = d + " as %" + w + "." + p + "f";
        // The digits Double.toString gives, rounded half up on the magnitude, the sign kept.
        String expected = new BigDecimal(Double.toString(Math.abs(d))).setScale(p, RoundingMode.HALF_UP).toPlainString();
        if (Double.compare(d, 0.0) < 0) expected = "-" + expected;
        expected = w > 0 ? String.format(Locale.ROOT, "%" + w + "s", expected) : String.format(Locale.ROOT, "%-" + -w + "s", expected);
        assertEquals(what, expected, plain);
        if (FormFn.PLAIN_MATCHES_FORMAT) {
            assertEquals(what, String.format(Locale.ROOT, "%" + w + "." + p + "f", d), plain);
        }
    }
}
