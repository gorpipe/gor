package org.gorpipe.gornew.functions;

import org.gorpipe.exceptions.GorDataException;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.DoubleColumn;
import org.gorpipe.gornew.api.NullBitmap;

import java.util.List;

/**
 * {@code FLOAT(x)} and {@code FLOAT(x, default)}, as old gorpipe has them.
 *
 * Of a number, the number as a double: old gorpipe works the argument out as a double, so an empty
 * whole-number cell is NaN, not 0 (the planner compiles the argument so). Of text, the text parsed
 * as a double, which fails on text that is not a number, the empty text included. With a default,
 * text that is not a number, or an empty cell, is the default.
 */
public final class FloatFn implements GorFunction {

    @Override
    public String name() {
        return "float";
    }

    @Override
    public DataType returnType(List<DataType> argTypes) {
        UpperFn.require(argTypes.size() == 1 || argTypes.size() == 2, "float requires 1 or 2 arguments");
        UpperFn.require(argTypes.get(0).isNumeric() || argTypes.get(0) == DataType.STRING,
                "float requires a number or text");
        if (argTypes.size() == 2) {
            UpperFn.require(argTypes.get(1).isNumeric() || argTypes.get(1) == DataType.STRING,
                    "float's default must be a number");
        }
        return DataType.DOUBLE;
    }

    @Override
    public boolean mayFail(List<DataType> argTypes) {
        return argTypes.size() == 1 && argTypes.get(0) == DataType.STRING;
    }

    @Override
    public ColumnVector evaluate(List<ColumnVector> args, int rowCount) {
        ColumnVector x = args.get(0);
        ColumnVector dflt = args.size() > 1 ? args.get(1) : null;
        double[] out = new double[rowCount];
        boolean text = x.type() == DataType.STRING;
        for (int i = 0; i < rowCount; i++) {
            if (dflt != null) {
                // Old gorpipe reads the first argument as text here, whatever its type; gornew
                // evaluates it so only for text (see NativeExpressions).
                out[i] = text ? parse(x.isNull(i) ? "" : x.getString(i), dflt.getDouble(i)) : x.getDouble(i);
            } else if (text) {
                out[i] = parse(x.isNull(i) ? "" : x.getString(i));
            } else {
                out[i] = x.isNull(i) ? Double.NaN : x.getDouble(i);
            }
        }
        return new DoubleColumn(out, new NullBitmap(rowCount));
    }

    /** Text as old gorpipe reads it as a double, failing as it does. */
    static double parse(String s) {
        try {
            if (mayBeDouble(s)) return Double.parseDouble(s);
        } catch (NumberFormatException e) {
            // Failed as below.
        }
        throw new GorDataException("'" + s + "' is not a valid number");
    }

    private static double parse(String s, double dflt) {
        if (!mayBeDouble(s)) return dflt;
        try {
            return Double.parseDouble(s);
        } catch (NumberFormatException e) {
            return dflt;
        }
    }

    /**
     * False only for text {@link Double#parseDouble} refuses: after the blanks it skips, a double
     * starts with a digit, a sign, a point, or the N of NaN or the I of Infinity. Refusing text
     * here costs nothing; refusing it there costs an exception, which on a column of names is one
     * a row.
     */
    static boolean mayBeDouble(String s) {
        int i = 0;
        int n = s.length();
        while (i < n && s.charAt(i) <= ' ') i++;
        if (i == n) return false;
        char c = s.charAt(i);
        return (c >= '0' && c <= '9') || c == '+' || c == '-' || c == '.' || c == 'N' || c == 'I';
    }
}
