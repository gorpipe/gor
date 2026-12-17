package org.gorpipe.gornew.physical.expr;

import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.DoubleColumn;
import org.gorpipe.gornew.api.IntColumn;
import org.gorpipe.gornew.api.NullBitmap;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.StringColumn;
import org.gorpipe.gornew.api.kernels.FilterKernel;
import org.gorpipe.gornew.api.kernels.Kernels;
import org.gorpipe.gornew.physical.PhysicalExpr;

/**
 * IF with a branch that can fail on a row, worked out as old gorpipe works it out: each branch
 * only for the rows the condition picks it for, so {@code if(isfloat(x), float(x), 0)} does not
 * fail on text that is not a number. An IF whose branches cannot fail works both out for every
 * row ({@link org.gorpipe.gornew.functions.IfFn}), which is the same answer, faster.
 */
public record LazyIfExpr(PhysicalExpr cond, PhysicalExpr then, PhysicalExpr otherwise, DataType type)
        implements PhysicalExpr {

    @Override
    public ColumnVector evaluate(RecordBatch batch) {
        return evaluate(batch, Kernels.genericFilter());
    }

    @Override
    public ColumnVector evaluate(RecordBatch batch, FilterKernel filter) {
        ColumnVector c = cond.evaluate(batch, filter);
        int n = batch.rowCount();
        boolean[] pick = new boolean[n];
        // A condition with no answer picks the else branch, as IfFn has it.
        for (int i = 0; i < n; i++) pick[i] = !c.isNull(i) && c.getBoolean(i);
        OnRows a = OnRows.of(then, batch, filter, pick, true);
        OnRows b = OnRows.of(otherwise, batch, filter, pick, false);
        NullBitmap nulls = new NullBitmap(n);
        switch (type) {
            case INT -> {
                int[] out = new int[n];
                for (int i = 0; i < n; i++) {
                    OnRows v = pick[i] ? a : b;
                    int j = v.row(i);
                    if (v.values().isNull(j)) nulls.setNull(i);
                    else out[i] = v.values().getInt(j);
                }
                return new IntColumn(out, nulls);
            }
            case DOUBLE -> {
                double[] out = new double[n];
                for (int i = 0; i < n; i++) {
                    OnRows v = pick[i] ? a : b;
                    int j = v.row(i);
                    if (v.values().isNull(j)) nulls.setNull(i);
                    else out[i] = v.values().getDouble(j);
                }
                return new DoubleColumn(out, nulls);
            }
            default -> {
                String[] out = new String[n];
                for (int i = 0; i < n; i++) {
                    OnRows v = pick[i] ? a : b;
                    int j = v.row(i);
                    if (v.values().isNull(j)) nulls.setNull(i);
                    else out[i] = v.values().getString(j);
                }
                return new StringColumn(out, nulls);
            }
        }
    }
}
