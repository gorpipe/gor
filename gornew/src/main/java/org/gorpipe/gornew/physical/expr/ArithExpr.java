package org.gorpipe.gornew.physical.expr;

import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.DoubleColumn;
import org.gorpipe.gornew.api.IntColumn;
import org.gorpipe.gornew.api.NullBitmap;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.logical.BinaryOp;
import org.gorpipe.gornew.physical.PhysicalExpr;

public record ArithExpr(PhysicalExpr left, BinaryOp op, PhysicalExpr right, DataType type) implements PhysicalExpr {

    public ArithExpr {
        if (!op.isArithmetic()) throw new IllegalArgumentException("Not arithmetic: " + op);
    }

    @Override
    public ColumnVector evaluate(RecordBatch batch) {
        ColumnVector l = left.evaluate(batch);
        ColumnVector r = right.evaluate(batch);
        int n = batch.rowCount();
        NullBitmap nulls = new NullBitmap(n);
        if (type == DataType.INT) {
            int[] out = new int[n];
            for (int i = 0; i < n; i++) {
                if (l.isNull(i) || r.isNull(i)) { nulls.setNull(i); continue; }
                int a = l.getInt(i), b = r.getInt(i);
                out[i] = applyInt(a, b);
            }
            return new IntColumn(out, nulls);
        }
        double[] out = new double[n];
        for (int i = 0; i < n; i++) {
            if (l.isNull(i) || r.isNull(i)) { nulls.setNull(i); continue; }
            double a = l.getDouble(i), b = r.getDouble(i);
            out[i] = applyDouble(a, b);
        }
        return new DoubleColumn(out, nulls);
    }

    private int applyInt(int a, int b) {
        return switch (op) {
            case ADD -> a + b;
            case SUB -> a - b;
            case MUL -> a * b;
            case DIV -> a / b;
            case MOD -> a % b;
            default -> throw new IllegalStateException();
        };
    }

    private double applyDouble(double a, double b) {
        return switch (op) {
            case ADD -> a + b;
            case SUB -> a - b;
            case MUL -> a * b;
            case DIV -> a / b;
            case MOD -> a % b;
            default -> throw new IllegalStateException();
        };
    }
}
