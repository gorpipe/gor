package org.gorpipe.gornew.api;

/**
 * How a cell's text reads as a value: the one place for the rules, so every row model and every
 * command reads the same text the same way.
 *
 * <h2>Typed columns</h2>
 * A column typed INT, LONG or BOOLEAN reads its text by {@link #integral} and {@link #isTrue}.
 * Every row model reads text into a typed column, at read time or when a cell is first asked
 * for, and they agree because they call these.
 *
 * <h2>Old gorpipe's reading of a cell as a number</h2>
 * Old gorpipe reads a cell as a number differently from one command to the next, and gornew
 * answers as each command does:
 * <ul>
 *   <li>{@link #forAggregate} — GROUP and GRANNO's {@code colAsDouble}: a cell with no number
 *       in it is passed over (NaN), never an error.</li>
 *   <li>{@link #forNumericSort} — SORT's {@code :n}: an empty cell sorts last (NaN), and text that
 *       is no number sorts as 0.</li>
 *   <li>{@link #orFail} — ATMAX, ATMIN and MERGE {@code -c}: an empty cell is NaN, and text that
 *       is no number fails the query.</li>
 * </ul>
 */
public final class CellValues {

    private CellValues() {}

    // --- typed columns ---

    /**
     * An integral column's text. A decimal rendering of a whole number, such as "42.0" — a LONG
     * that travelled through a double-backed column arrives in that form — is accepted; a real
     * fraction, or text that is no number, is an error.
     */
    public static long integral(String text) {
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException notAnInteger) {
            double d = Double.parseDouble(text);
            // A whole number past a long's range is as much an error as a fraction.
            if (d != Math.rint(d) || d >= 0x1p63 || d < -0x1p63) {
                throw new NumberFormatException("Not an integer value for an integral column: " + text);
            }
            return (long) d;
        }
    }

    /**
     * An INT column's value, read from its text by {@link #integral}: one that does not fit an
     * int is an error rather than a different number.
     *
     * Old gorpipe does not answer so: it takes a {@code ##types} line as a hint and reads such a
     * value as the wider number it is. gornew holds a column to its declared type, so where a file
     * whose {@code ##types} line understates its values is read as that type — arithmetic on an
     * INT column — it fails where old gorpipe reads on. A comparison reads the value whole and
     * answers as old gorpipe does. A file with no {@code ##types} line has its types worked out
     * from its values and reads as old gorpipe does.
     */
    public static int toInt(long value) {
        if (value != (int) value) {
            throw new NumberFormatException("Not an int value for an INT column: " + value);
        }
        return (int) value;
    }

    /** {@link #integral(String)} of {@code [from, to)} of {@code text}. */
    public static long integral(CharSequence text, int from, int to) {
        try {
            return Long.parseLong(text, from, to, 10);
        } catch (NumberFormatException notAnInteger) {
            return integral(text.subSequence(from, to).toString());
        }
    }

    /** True when {@code [from, to)} spells "true", case ignored — what Boolean.parseBoolean accepts. */
    public static boolean isTrue(CharSequence text, int from, int to) {
        if (to - from != 4) return false;
        return (text.charAt(from) | 0x20) == 't'
                && (text.charAt(from + 1) | 0x20) == 'r'
                && (text.charAt(from + 2) | 0x20) == 'u'
                && (text.charAt(from + 3) | 0x20) == 'e';
    }

    /** {@link #isTrue(CharSequence, int, int)} of bytes. */
    public static boolean isTrue(byte[] text, int from, int to) {
        if (to - from != 4) return false;
        return (text[from] | 0x20) == 't'
                && (text[from + 1] | 0x20) == 'r'
                && (text[from + 2] | 0x20) == 'u'
                && (text[from + 3] | 0x20) == 'e';
    }

    // --- old gorpipe, command by command ---

    /**
     * A cell as GROUP and GRANNO read it, {@link #forAggregate(String)}: the column's number where
     * it holds one, otherwise its text read as old gorpipe reads it. Null is NaN.
     */
    public static double forAggregate(ColumnVector v, int r) {
        if (v.isNull(r)) return Double.NaN;
        try {
            return v.getDouble(r);
        } catch (RuntimeException notANumber) {
            return forAggregate(v.getString(r));
        }
    }

    /**
     * Text as the number old gorpipe's {@code colAsDouble} reads from it, or NaN where it reads
     * none: spaces around it dropped, text starting with inf, -inf or nan (case ignored) infinite
     * or not a number, otherwise what {@link Double#parseDouble} reads, and anything else NaN.
     */
    public static double forAggregate(String text) {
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

    /**
     * Text as SORT's {@code :n} reads it: null is NaN, which {@link Double#compare} ranks above
     * every number, so an empty cell sorts last; text that is no number sorts as 0.
     */
    public static double forNumericSort(String text) {
        if (text == null) return Double.NaN;
        try {
            return Double.parseDouble(text);
        } catch (NumberFormatException notANumber) {
            return 0;
        }
    }

    /**
     * Text as ATMAX, ATMIN and MERGE {@code -c} read it: null or empty is NaN, a number is itself,
     * and anything else fails with {@code what} in the message.
     */
    public static double orFail(String text, java.util.function.Supplier<String> what) {
        if (text == null || text.isEmpty()) return Double.NaN;
        try {
            return Double.parseDouble(text);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(what.get(), e);
        }
    }
}
