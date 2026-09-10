package org.gorpipe.gornew.functions;

import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.NullBitmap;
import org.gorpipe.gornew.api.StringColumn;

import java.util.List;

public final class LowerFn implements GorFunction {

    @Override
    public String name() {
        return "lower";
    }

    @Override
    public DataType returnType(List<DataType> argTypes) {
        UpperFn.require(argTypes.size() == 1, "lower requires 1 argument");
        return DataType.STRING;
    }

    @Override
    public ColumnVector evaluate(List<ColumnVector> args, int rowCount) {
        ColumnVector in = args.get(0);
        String[] out = new String[rowCount];
        NullBitmap nulls = new NullBitmap(rowCount);
        // The input goes through a reused builder rather than a String per row: under Arrow that
        // would allocate a byte array and a String for every value before any case folding. The
        // output column holds Strings, so one per row is unavoidable there.
        StringBuilder scratch = new StringBuilder();
        for (int i = 0; i < rowCount; i++) {
            if (in.isNull(i)) {
                nulls.setNull(i);
                continue;
            }
            scratch.setLength(0);
            in.appendTo(scratch, i);
            fold(scratch);
            out[i] = scratch.toString();
        }
        return new StringColumn(out, nulls);
    }

    /**
     * Case-folds in place.
     *
     * Character.toLowerCase is per character, so it does not handle the few locale and multi-character
     * mappings String.toLowerCase does — a German sharp s stays one character rather than becoming two.
     * Every value gornew folds in practice is ASCII, and the same limit applies to the old engine,
     * which folds with a per-character loop too.
     */
    private static void fold(StringBuilder sb) {
        for (int i = 0; i < sb.length(); i++) {
            sb.setCharAt(i, Character.toLowerCase(sb.charAt(i)));
        }
    }
}
