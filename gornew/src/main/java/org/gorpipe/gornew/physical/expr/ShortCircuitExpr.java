package org.gorpipe.gornew.physical.expr;

import org.gorpipe.gornew.api.BooleanColumn;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.NullBitmap;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.kernels.FilterKernel;
import org.gorpipe.gornew.api.kernels.Kernels;
import org.gorpipe.gornew.physical.PhysicalExpr;

/**
 * AND or OR whose right side can fail on a row, worked out as old gorpipe works it out: the
 * right side only where the left does not decide — where it is true for AND, false for OR — so
 * {@code isfloat(x) and float(x) > 1} does not fail on text that is not a number.
 */
public record ShortCircuitExpr(boolean and, PhysicalExpr left, PhysicalExpr right) implements PhysicalExpr {

    @Override
    public DataType type() {
        return DataType.BOOLEAN;
    }

    @Override
    public ColumnVector evaluate(RecordBatch batch) {
        return evaluate(batch, Kernels.genericFilter());
    }

    @Override
    public ColumnVector evaluate(RecordBatch batch, FilterKernel filter) {
        ColumnVector l = left.evaluate(batch, filter);
        int n = batch.rowCount();
        boolean[] decided = new boolean[n];
        for (int i = 0; i < n; i++) {
            decided[i] = !l.isNull(i) && l.getBoolean(i) != and;
        }
        OnRows r = OnRows.of(right, batch, filter, decided, false);
        boolean[] out = new boolean[n];
        NullBitmap nulls = new NullBitmap(n);
        for (int i = 0; i < n; i++) {
            if (decided[i]) {
                out[i] = !and;
                continue;
            }
            int j = r.row(i);
            boolean rNull = r.values().isNull(j);
            boolean rv = !rNull && r.values().getBoolean(j);
            // The left is true for AND (false for OR) or has no answer; the right decides.
            if (!rNull && rv != and) out[i] = !and;
            else if (rNull || l.isNull(i)) nulls.setNull(i);
            else out[i] = and;
        }
        return new BooleanColumn(out, nulls);
    }
}
