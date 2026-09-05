package org.gorpipe.gornew.functions;

import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.IntColumn;
import org.gorpipe.gornew.api.NullBitmap;

import java.util.List;

public final class LenFn implements GorFunction {

    @Override
    public String name() {
        return "len";
    }

    @Override
    public DataType returnType(List<DataType> argTypes) {
        UpperFn.require(argTypes.size() == 1, "len requires 1 argument");
        return DataType.INT;
    }

    @Override
    public ColumnVector evaluate(List<ColumnVector> args, int rowCount) {
        ColumnVector in = args.get(0);
        int[] out = new int[rowCount];
        NullBitmap nulls = new NullBitmap(rowCount);
        for (int i = 0; i < rowCount; i++) {
            if (in.isNull(i)) nulls.setNull(i);
            else out[i] = in.getString(i).length();
        }
        return new IntColumn(out, nulls);
    }
}
