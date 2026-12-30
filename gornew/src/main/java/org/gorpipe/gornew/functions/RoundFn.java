package org.gorpipe.gornew.functions;

import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.IntColumn;

import java.util.List;

/**
 * {@code ROUND(x)}, as old gorpipe has it: the number worked out as a double (an empty cell is
 * NaN, which rounds to 0), rounded half up by {@link Math#round(double)} and cut to an int.
 */
public final class RoundFn implements GorFunction {

    @Override
    public String name() {
        return "round";
    }

    @Override
    public DataType returnType(List<DataType> argTypes) {
        UpperFn.require(argTypes.size() == 1 && argTypes.get(0).isNumeric(), "round takes a number");
        return DataType.INT;
    }

    @Override
    public ColumnVector evaluate(List<ColumnVector> args, int rowCount) {
        ColumnVector x = args.get(0);
        int[] out = new int[rowCount];
        for (int i = 0; i < rowCount; i++) {
            out[i] = (int) Math.round(x.isNull(i) ? Double.NaN : x.getDouble(i));
        }
        return new IntColumn(out);
    }
}
