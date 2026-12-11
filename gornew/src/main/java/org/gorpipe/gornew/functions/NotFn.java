package org.gorpipe.gornew.functions;

import org.gorpipe.gornew.api.BooleanColumn;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;

import java.util.List;

/**
 * {@code NOT(condition)}: old gorpipe takes NOT only before a condition in brackets. A condition
 * with no answer is taken as false, as WHERE takes it, so NOT of it is true.
 */
public final class NotFn implements GorFunction {

    @Override
    public String name() {
        return "not";
    }

    @Override
    public DataType returnType(List<DataType> argTypes) {
        UpperFn.require(argTypes.size() == 1, "not requires 1 argument");
        UpperFn.require(argTypes.get(0) == DataType.BOOLEAN, "not requires a condition");
        return DataType.BOOLEAN;
    }

    @Override
    public ColumnVector evaluate(List<ColumnVector> args, int rowCount) {
        ColumnVector c = args.get(0);
        boolean[] out = new boolean[rowCount];
        for (int i = 0; i < rowCount; i++) out[i] = c.isNull(i) || !c.getBoolean(i);
        return new BooleanColumn(out);
    }
}
