package org.gorpipe.gornew.functions;

import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.NullBitmap;
import org.gorpipe.gornew.api.StringColumn;

import java.util.List;

public final class SubstrFn implements GorFunction {

    @Override
    public String name() {
        return "substr";
    }

    @Override
    public DataType returnType(List<DataType> argTypes) {
        UpperFn.require(argTypes.size() == 2 || argTypes.size() == 3,
                "substr requires 2 or 3 arguments");
        UpperFn.require(argTypes.get(0) == DataType.STRING, "substr arg1 must be STRING");
        UpperFn.require(argTypes.get(1).isNumeric(), "substr arg2 must be numeric");
        if (argTypes.size() == 3) {
            UpperFn.require(argTypes.get(2).isNumeric(), "substr arg3 must be numeric");
        }
        return DataType.STRING;
    }

    @Override
    public ColumnVector evaluate(List<ColumnVector> args, int rowCount) {
        ColumnVector s = args.get(0);
        ColumnVector start = args.get(1);
        ColumnVector end = args.size() == 3 ? args.get(2) : null;
        String[] out = new String[rowCount];
        NullBitmap nulls = new NullBitmap(rowCount);
        for (int i = 0; i < rowCount; i++) {
            if (s.isNull(i) || start.isNull(i) || (end != null && end.isNull(i))) {
                nulls.setNull(i);
                continue;
            }
            String str = s.getString(i);
            int from = clamp(start.getInt(i), 0, str.length());
            int to = end == null ? str.length() : clamp(end.getInt(i), from, str.length());
            out[i] = str.substring(from, to);
        }
        return new StringColumn(out, nulls);
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
