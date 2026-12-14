package org.gorpipe.compat;

import java.util.regex.Pattern;

/**
 * Compares two serialised outputs, exactly or, when asked, with a relative
 * tolerance on floating-point cells.
 *
 * The tolerance is for another implementation, whose doubles may print with a
 * different last digit or exponent style (-Dcompat.numericTolerance=1e-9). It
 * applies only where both cells are floating-point literals, with a decimal
 * point or an exponent: 3 against 3.0, or 007 against 7, are differences in
 * what the engine computed and still fail. NaN and Infinity match only
 * themselves; headers, row counts and every other cell must match exactly.
 */
public final class OutputComparison {

    public static final String TOLERANCE_PROPERTY = "compat.numericTolerance";

    private static final Pattern FLOAT =
            Pattern.compile("[-+]?(\\d+\\.\\d*|\\.\\d+|\\d+(\\.\\d*)?[eE][-+]?\\d+)");

    private OutputComparison() {
    }

    /** The tolerance the system properties ask for; 0 means exact. */
    public static double tolerance() {
        String t = System.getProperty(TOLERANCE_PROPERTY);
        return t == null || t.isBlank() ? 0 : Double.parseDouble(t.trim());
    }

    public static boolean equal(String actual, String expected, double tolerance) {
        if (actual.equals(expected)) {
            return true;
        }
        if (tolerance <= 0) {
            return false;
        }
        String[] a = actual.split("\n", -1);
        String[] e = expected.split("\n", -1);
        if (a.length != e.length || !a[0].equals(e[0])) {
            return false;
        }
        for (int i = 1; i < a.length; i++) {
            String[] ac = a[i].split("\t", -1);
            String[] ec = e[i].split("\t", -1);
            if (ac.length != ec.length) {
                return false;
            }
            for (int j = 0; j < ac.length; j++) {
                if (!ac[j].equals(ec[j]) && !close(ac[j], ec[j], tolerance)) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean close(String a, String b, double tolerance) {
        if (!FLOAT.matcher(a).matches() || !FLOAT.matcher(b).matches()) {
            return false;
        }
        double x = Double.parseDouble(a);
        double y = Double.parseDouble(b);
        double scale = Math.max(Math.abs(x), Math.abs(y));
        return Math.abs(x - y) <= tolerance * Math.max(scale, Double.MIN_NORMAL);
    }
}
