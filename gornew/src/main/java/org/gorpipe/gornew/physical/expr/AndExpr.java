package org.gorpipe.gornew.physical.expr;

import org.gorpipe.gornew.api.BooleanColumn;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.NullBitmap;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.physical.PhysicalExpr;

public record AndExpr(PhysicalExpr left, PhysicalExpr right) implements PhysicalExpr {

    @Override
    public DataType type() {
        return DataType.BOOLEAN;
    }

    @Override
    public ColumnVector evaluate(RecordBatch batch) {
        return eval(batch, org.gorpipe.gornew.api.kernels.Kernels.genericFilter());
    }

    /** Forwards the kernel, so a comparison under an AND or an OR still reaches the model's. */
    @Override
    public ColumnVector evaluate(RecordBatch batch,
                                 org.gorpipe.gornew.api.kernels.FilterKernel filter) {
        return eval(batch, filter);
    }

    private ColumnVector eval(RecordBatch batch,
                              org.gorpipe.gornew.api.kernels.FilterKernel filter) {
        ColumnVector l = left.evaluate(batch, filter);
        ColumnVector r = right.evaluate(batch, filter);
        int n = batch.rowCount();
        boolean[] out = new boolean[n];
        NullBitmap nulls = new NullBitmap(n);
        for (int i = 0; i < n; i++) {
            boolean lNull = l.isNull(i);
            boolean rNull = r.isNull(i);
            boolean lv = !lNull && l.getBoolean(i);
            boolean rv = !rNull && r.getBoolean(i);
            // SQL 3VL: FALSE AND anything = FALSE
            if ((!lNull && !lv) || (!rNull && !rv)) {
                out[i] = false;
            } else if (lNull || rNull) {
                nulls.setNull(i);
            } else {
                out[i] = true;
            }
        }
        return new BooleanColumn(out, nulls);
    }
}
