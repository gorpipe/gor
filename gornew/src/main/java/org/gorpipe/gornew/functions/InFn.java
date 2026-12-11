package org.gorpipe.gornew.functions;

import org.gorpipe.gornew.api.BooleanColumn;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * {@code text IN ('a', 'b', ...)}: whether the text is one of the quoted values, compared
 * exactly. Old gorpipe takes only quoted values in the list and compares as text; an empty cell
 * is the empty text.
 */
public final class InFn implements GorFunction {

    /** The name the parser gives {@code x IN (...)}: not a name a query can call. */
    public static final String NAME = "@in";

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public DataType returnType(List<DataType> argTypes) {
        UpperFn.require(argTypes.size() >= 2, "in requires a value and a list");
        for (DataType t : argTypes) UpperFn.require(t == DataType.STRING, "in compares text only");
        return DataType.BOOLEAN;
    }

    @Override
    public ColumnVector evaluate(List<ColumnVector> args, int rowCount) {
        ColumnVector v = args.get(0);
        if (rowCount == 0) return new BooleanColumn(new boolean[0]);
        Set<String> values = new HashSet<>();
        for (int k = 1; k < args.size(); k++) values.add(text(args.get(k), 0));
        boolean[] out = new boolean[rowCount];
        for (int i = 0; i < rowCount; i++) out[i] = values.contains(text(v, i));
        return new BooleanColumn(out);
    }

    private static String text(ColumnVector c, int i) {
        if (c.isNull(i)) return "";
        String s = c.getString(i);
        return s == null ? "" : s;
    }
}
