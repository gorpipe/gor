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
