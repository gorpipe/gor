package org.gorpipe.gornew.api;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.SplittableRandom;

import static org.junit.Assert.assertEquals;

/** {@link Digits#write(double, byte[], int)} spells every double as Double.toString does. */
public class DigitsTest {

    private final byte[] buf = new byte[Digits.MAX_DOUBLE_BYTES + 8];

    @Test
    public void edgeValuesAreSpelledAsDoubleToString() {
        double[] values = {0.0, -0.0, 1.0, -1.0, 0.1, 0.2, 0.3, 0.1 + 0.2, 1.0 / 3, 2.0 / 3,
                0.001, 0.000999999, 9999999.0, 9999999.5, 1e7, 1e7 - 1e-9, 1.5e-3, 123.456,
                5e-324, Double.MIN_NORMAL, Double.MAX_VALUE, Double.NaN,
                Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, 4.35, 0.07, 100.5, 1234567.0,
                1200000.0, 2.5, 0.125, 999.9999999999999, 0.0010000000000000002, Math.PI, Math.E,
                Math.nextUp(1.0), Math.nextDown(1.0), Math.nextUp(1e-3), Math.nextDown(1e7)};
        for (double v : values) {
            check(v);
            check(-v);
        }
    }

    @Test
    public void shortDecimalsAreSpelledAsDoubleToString() {
        SplittableRandom rnd = new SplittableRandom(42);
        for (int i = 0; i < 2_000_000; i++) {
            int places = rnd.nextInt(0, 10);
            long digits = rnd.nextLong(0, 100_000_000_000L);
            check(digits / Math.pow(10, places));
            check(rnd.nextInt(0, 10_000_000) + rnd.nextInt(0, 1000) / 1000.0);
        }
    }

    @Test
    public void arbitraryDoublesAreSpelledAsDoubleToString() {
        SplittableRandom rnd = new SplittableRandom(7);
        for (int i = 0; i < 2_000_000; i++) {
            check(Double.longBitsToDouble(rnd.nextLong()));
            check(rnd.nextDouble() * Math.pow(10, rnd.nextInt(-4, 8)));
            check(Math.nextUp(rnd.nextInt(0, 1_000_000) / 100.0));
        }
    }

    private void check(double v) {
        int n = Digits.write(v, buf, 3);
        assertEquals("bits " + Double.doubleToRawLongBits(v), Double.toString(v),
                new String(buf, 3, n, StandardCharsets.US_ASCII));
    }
}
