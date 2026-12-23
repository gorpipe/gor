package org.gorpipe.gornew.functions;

import org.gorpipe.exceptions.GorDataException;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.IntColumn;
import org.gorpipe.gornew.api.NullBitmap;

import java.util.List;

/**
 * {@code INT(x)}, as old gorpipe has it.
 *
 * Of a whole number, worked out as a long (the planner compiles the argument so), the number,
 * failing if it is out of an int's range. Of a double, the double cut toward zero, NaN as 0,
 * failing if it is out of an int's range. Of text, the text parsed as a double and cut, NaN as 0
 * and out of range to the nearest int, failing on text that is not a number.
 */
public final class IntFn implements GorFunction {

    @Override
    public String name() {
        return "int";
    }

    @Override
    public DataType returnType(List<DataType> argTypes) {
        UpperFn.require(argTypes.size() == 1, "int requires 1 argument");
        UpperFn.require(argTypes.get(0).isNumeric() || argTypes.get(0) == DataType.STRING,
                "int requires a number or text");
        return DataType.INT;
    }

    @Override
    public boolean mayFail(List<DataType> argTypes) {
        return true;
    }

    @Override
    public ColumnVector evaluate(List<ColumnVector> args, int rowCount) {
        ColumnVector x = args.get(0);
        int[] out = new int[rowCount];
        switch (x.type()) {
            case STRING -> {
                for (int i = 0; i < rowCount; i++) {
                    out[i] = (int) FloatFn.parse(x.isNull(i) ? "" : x.getString(i));
                }
            }
            case DOUBLE -> {
                for (int i = 0; i < rowCount; i++) {
                    double d = x.isNull(i) ? Double.NaN : x.getDouble(i);
                    if (d > Integer.MAX_VALUE || d < Integer.MIN_VALUE) {
                        throw new GorDataException(d + " is too large for an int value");
                    }
                    out[i] = (int) d;
                }
            }
            default -> {
                for (int i = 0; i < rowCount; i++) {
                    long l = x.isNull(i) ? 0 : x.getLong(i);
                    if (l > Integer.MAX_VALUE || l < Integer.MIN_VALUE) {
                        throw new GorDataException(l + " is too large for an int value");
                    }
                    out[i] = (int) l;
                }
            }
        }
        return new IntColumn(out, new NullBitmap(rowCount));
    }
}
