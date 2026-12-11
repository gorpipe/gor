package org.gorpipe.gornew.functions;

import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.NullBitmap;
import org.gorpipe.gornew.api.StringColumn;

import java.util.List;
import java.util.Locale;

/**
 * {@code FORM(x, width, precision)}, {@code GFORM} and {@code EFORM}, as old gorpipe has them: the
 * number formatted with {@code %width.precisionf} ({@code g}, {@code e}) in the root locale, and
 * NaN written as {@code NaN}, without the width. Old gorpipe works the number out as a double, so
 * an empty whole-number cell is NaN (the planner compiles the argument so).
 *
 * FORM is written without {@link String#format} where that is known to give the same text: from
 * Java 21 on, {@code %f} rounds the digits {@link Double#toString(double)} gives, half up, and so
 * does {@link #plain}. Anything else — GFORM, EFORM, an infinity, a width of 0, an older Java — is
 * formatted as old gorpipe formats it.
 */
public final class FormFn implements GorFunction {

    private final String name;
    private final char conversion;

    private FormFn(String name, char conversion) {
        this.name = name;
        this.conversion = conversion;
    }

    public static FormFn form() {
        return new FormFn("form", 'f');
    }

    public static FormFn gform() {
        return new FormFn("gform", 'g');
    }

    public static FormFn eform() {
        return new FormFn("eform", 'e');
    }

    @Override
    public String name() {
        return name;
    }

    /** The format old gorpipe builds from a width and a precision. */
    public static String pattern(int width, int precision, char conversion) {
        return "%" + width + "." + precision + conversion;
    }

    /** The conversion of the named function: f, g or e. */
    public static char conversionOf(String fn) {
        return switch (fn.toLowerCase(Locale.ROOT)) {
            case "gform" -> 'g';
            case "eform" -> 'e';
            default -> 'f';
        };
    }

    /**
     * Whether {@code %f} formats the digits of {@link Double#toString(double)}, rounded half up,
     * as {@link #plain} does: from Java 21 on, the two share one algorithm.
     */
    static final boolean PLAIN_MATCHES_FORMAT = Runtime.version().feature() >= 21;

    /**
     * {@code d} written as {@code String.format(Locale.ROOT, "%<width>.<precision>f", d)} writes it
     * from Java 21 on, for a finite {@code d} and a width other than 0: the shortest digits that
     * read back as {@code d}, rounded half up to {@code precision} decimals, a minus sign for any
     * negative number, -0.0 included, and spaces up to the width — before the number, or after it
     * when the width is negative.
     */
    static String plain(double d, int width, int precision, StringBuilder sb) {
        sb.setLength(0);
        boolean negative = Double.compare(d, 0.0) < 0;
        String text = Double.toString(Math.abs(d));
        // The digits, with no point, and where the point goes: the value is 0.<digits> * 10^point.
        int exp = 0;
        int e = text.indexOf('E');
        int end = text.length();
        if (e >= 0) {
            exp = Integer.parseInt(text, e + 1, text.length(), 10);
            end = e;
        }
        char[] digits = new char[end + 1];
        int n = 0;
        int dot = -1;
        for (int i = 0; i < end; i++) {
            char c = text.charAt(i);
            if (c == '.') dot = i;
            else digits[n++] = c;
        }
        int point = (dot < 0 ? end : dot) + exp;
        // Leading zeros only move the point.
        int lead = 0;
        while (lead < n && digits[lead] == '0') lead++;
        if (lead > 0) {
            System.arraycopy(digits, lead, digits, 0, n - lead);
            n -= lead;
            point -= lead;
        }
        // Keep the digits down to the precision's place, rounding half up on the first one cut.
        int keep = point + precision;
        if (keep < 0 || n == 0) {
            n = 0;
            point = 0;
        } else if (keep < n) {
            boolean up = digits[keep] >= '5';
            n = keep;
            if (up) {
                int i = n - 1;
                while (i >= 0 && digits[i] == '9') digits[i--] = '0';
                if (i >= 0) {
                    digits[i]++;
                } else {
                    // Carried past the first digit: one more digit before the point.
                    System.arraycopy(digits, 0, digits, 1, n);
                    digits[0] = '1';
                    n++;
                    point++;
                }
            }
        }
        if (negative) sb.append('-');
        if (point <= 0) {
            sb.append('0');
        } else {
            for (int i = 0; i < point; i++) sb.append(i < n ? digits[i] : '0');
        }
        if (precision > 0) {
            sb.append('.');
            for (int k = 0; k < precision; k++) {
                int i = point + k;
                sb.append(i >= 0 && i < n ? digits[i] : '0');
            }
        }
        int w = Math.abs(width);
        if (sb.length() < w) {
            int pad = w - sb.length();
            if (width > 0) {
                sb.insert(0, " ".repeat(pad));
            } else {
                sb.append(" ".repeat(pad));
            }
        }
        return sb.toString();
    }

    @Override
    public DataType returnType(List<DataType> argTypes) {
        UpperFn.require(argTypes.size() == 3, name + " requires 3 arguments");
        UpperFn.require(argTypes.get(0).isNumeric() || argTypes.get(0) == DataType.STRING,
                name + " arg1 must be a number");
        UpperFn.require(argTypes.get(1) == DataType.INT && argTypes.get(2) == DataType.INT,
                name + " width and precision must be whole numbers");
        return DataType.STRING;
    }

    @Override
    public ColumnVector evaluate(List<ColumnVector> args, int rowCount) {
        ColumnVector x = args.get(0);
        ColumnVector w = args.get(1);
        ColumnVector p = args.get(2);
        String[] out = new String[rowCount];
        String fmt = null;
        StringBuilder sb = conversion == 'f' && PLAIN_MATCHES_FORMAT ? new StringBuilder(24) : null;
        int lastW = 0;
        int lastP = 0;
        for (int i = 0; i < rowCount; i++) {
            double d = x.isNull(i) ? Double.NaN : x.getDouble(i);
            if (Double.isNaN(d)) {
                out[i] = "NaN";
                continue;
            }
            int wi = w.getInt(i);
            int pi = p.getInt(i);
            if (sb != null && wi != 0 && !Double.isInfinite(d)) {
                out[i] = plain(d, wi, pi, sb);
                continue;
            }
            if (fmt == null || wi != lastW || pi != lastP) {
                fmt = pattern(wi, pi, conversion);
                lastW = wi;
                lastP = pi;
            }
            out[i] = String.format(Locale.ROOT, fmt, d);
        }
        return new StringColumn(out, new NullBitmap(rowCount));
    }
}
