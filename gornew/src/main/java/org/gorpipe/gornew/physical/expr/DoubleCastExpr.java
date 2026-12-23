package org.gorpipe.gornew.physical.expr;

import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.DoubleColumn;
import org.gorpipe.gornew.api.NullBitmap;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.physical.PhysicalExpr;

/**
 * A whole number read as a double, as old gorpipe reads every number in an expression it works
 * out as a double: an empty cell is NaN there, not 0.
 */
public record DoubleCastExpr(PhysicalExpr inner) implements PhysicalExpr {

    @Override
    public DataType type() {
        return DataType.DOUBLE;
    }

    @Override
    public ColumnVector evaluate(RecordBatch batch) {
        ColumnVector v = inner.evaluate(batch);
        int n = batch.rowCount();
        double[] out = new double[n];
        for (int i = 0; i < n; i++) out[i] = v.isNull(i) ? Double.NaN : v.getDouble(i);
        return new DoubleColumn(out, new NullBitmap(n));
    }
}
