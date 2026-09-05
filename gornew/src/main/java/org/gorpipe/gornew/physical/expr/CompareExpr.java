package org.gorpipe.gornew.physical.expr;

import org.gorpipe.gornew.api.BooleanColumn;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.NullBitmap;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.logical.BinaryOp;
import org.gorpipe.gornew.physical.PhysicalExpr;

public record CompareExpr(PhysicalExpr left, BinaryOp op, PhysicalExpr right) implements PhysicalExpr {

    @Override
    public DataType type() {
        return DataType.BOOLEAN;
    }

    @Override
    public ColumnVector evaluate(RecordBatch batch) {
        ColumnVector l = left.evaluate(batch);
        ColumnVector r = right.evaluate(batch);
        int n = batch.rowCount();
        boolean[] out = new boolean[n];
        NullBitmap nulls = new NullBitmap(n);
        boolean numeric = left.type().isNumeric() && right.type().isNumeric();

        for (int i = 0; i < n; i++) {
            if (l.isNull(i) || r.isNull(i)) {
                nulls.setNull(i);
                continue;
            }
            int cmp;
            if (numeric) {
                cmp = Double.compare(l.getDouble(i), r.getDouble(i));
            } else {
                cmp = l.getString(i).compareTo(r.getString(i));
            }
            out[i] = switch (op) {
                case EQ -> cmp == 0;
                case NE -> cmp != 0;
                case LT -> cmp < 0;
                case LE -> cmp <= 0;
                case GT -> cmp > 0;
                case GE -> cmp >= 0;
                default -> throw new IllegalStateException("Not a comparison op: " + op);
            };
        }
        return new BooleanColumn(out, nulls);
    }
}
