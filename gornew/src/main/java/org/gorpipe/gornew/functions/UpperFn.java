package org.gorpipe.gornew.functions;

import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.NullBitmap;
import org.gorpipe.gornew.api.StringColumn;

import java.util.List;

public final class UpperFn implements GorFunction {

    @Override
    public String name() {
        return "upper";
    }

    @Override
    public DataType returnType(List<DataType> argTypes) {
        require(argTypes.size() == 1, "upper requires 1 argument");
        return DataType.STRING;
    }

    @Override
    public ColumnVector evaluate(List<ColumnVector> args, int rowCount) {
        ColumnVector in = args.get(0);
        String[] out = new String[rowCount];
        NullBitmap nulls = new NullBitmap(rowCount);
        for (int i = 0; i < rowCount; i++) {
            if (in.isNull(i)) nulls.setNull(i);
            else out[i] = in.getString(i).toUpperCase();
        }
        return new StringColumn(out, nulls);
    }

    static void require(boolean cond, String msg) {
        if (!cond) throw new IllegalArgumentException(msg);
    }
}
