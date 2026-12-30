package org.gorpipe.gornew.functions;

import org.gorpipe.gornew.api.BooleanColumn;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;

import java.util.List;

/**
 * {@code ISINT(text)} and {@code ISFLOAT(text)}, as old gorpipe has them: whether the text parses
 * as an int, or as a double. The empty text is neither. Old gorpipe tests a column's text as it
 * is written, which gornew holds only for a column of text.
 */
public final class IsNumberFn implements GorFunction {

    private final boolean whole;

    private IsNumberFn(boolean whole) {
        this.whole = whole;
    }

    public static IsNumberFn isInt() {
        return new IsNumberFn(true);
    }

    public static IsNumberFn isFloat() {
        return new IsNumberFn(false);
    }

    @Override
    public String name() {
        return whole ? "isint" : "isfloat";
    }

    @Override
    public DataType returnType(List<DataType> argTypes) {
        UpperFn.require(argTypes.size() == 1, name() + " requires 1 argument");
        return DataType.BOOLEAN;
    }

    @Override
    public ColumnVector evaluate(List<ColumnVector> args, int rowCount) {
        ColumnVector x = args.get(0);
        boolean[] out = new boolean[rowCount];
        for (int i = 0; i < rowCount; i++) {
            out[i] = !x.isNull(i) && test(x.getString(i));
        }
        return new BooleanColumn(out);
    }

    private boolean test(String s) {
        if (s == null || s.isEmpty()) return false;
        // Text that cannot be a number is refused without the exception parsing it would cost.
        char c = s.charAt(0);
        if (whole ? !(c == '+' || c == '-' || Character.isDigit(c)) : !FloatFn.mayBeDouble(s)) return false;
        try {
            if (whole) Integer.parseInt(s);
            else Double.parseDouble(s);
            return true;
        } catch (NumberFormatException e) {
            return false;
        }
    }
}
