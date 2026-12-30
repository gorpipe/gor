package org.gorpipe.gornew;

import org.gorpipe.gornew.api.AsciiDoubles;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

/** Parsing a double from bytes must give exactly what {@link Double#parseDouble} gives. */
public class AsciiDoublesTest {

    @Test
    public void agreesWithTheJdkBitForBit() {
        List<String> cases = new ArrayList<>(List.of(
                "0", "-0", "0.0", "-0.0", "+1", "1.", ".5", "-.5", "+.5", "0.1", "0.2", "0.3",
                "1.7976931348623157", "9007199254740992", "9007199254740993", "123456789012345678",
                "12345678901234567890123", "0.0000000000000000000001", "0.00000000000000000000001",
                "3.14159265358979323846", "1e5", "1E-3", "-2.5e+10", "NaN", "-Infinity", "Infinity",
                "0.1429", "0.977", "4.35", "1.0d", "2f", "007.500", "-000.000",
                "99999999999999999999.5", "4503599627370497.5"));
        Random r = new Random(42);
        for (int n = 0; n < 200_000; n++) {
            StringBuilder sb = new StringBuilder();
            if (r.nextInt(4) == 0) sb.append('-');
            int whole = r.nextInt(12);
            for (int i = 0; i < whole; i++) sb.append((char) ('0' + r.nextInt(10)));
            if (r.nextBoolean()) {
                sb.append('.');
                int frac = r.nextInt(25);
                for (int i = 0; i < frac; i++) sb.append((char) ('0' + r.nextInt(10)));
            }
            cases.add(sb.toString());
        }
        for (String s : cases) {
            byte[] b = ("xx" + s + "yy").getBytes(StandardCharsets.US_ASCII);
            Double expected;
            try {
                expected = Double.parseDouble(s);
            } catch (NumberFormatException e) {
                expected = null;
            }
            try {
                double actual = AsciiDoubles.parse(b, 2, b.length - 2);
                if (expected == null) fail("accepted '" + s + "' as " + actual);
                assertEquals("'" + s + "'", Double.doubleToRawLongBits(expected),
                        Double.doubleToRawLongBits(actual));
            } catch (NumberFormatException e) {
                if (expected != null) fail("rejected '" + s + "'");
            }
        }
    }
}
