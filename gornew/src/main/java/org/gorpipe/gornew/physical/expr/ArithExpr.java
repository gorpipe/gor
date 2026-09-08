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
            double a = asDouble(l, i), b = asDouble(r, i);
            out[i] = applyDouble(a, b);
        }
        return new DoubleColumn(out, nulls);
    }

    /**
     * The cell as a number.
     *
     * A text column reaches arithmetic when its source carried no types, and its cells parse on
     * read. One that does not parse would otherwise surface as a bare NumberFormatException from
     * inside the parser, naming neither the value nor what was being attempted.
     */
    private static double asDouble(ColumnVector column, int row) {
        try {
            return column.getDouble(row);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Cannot use '" + column.getString(row)
                    + "' as a number in arithmetic", e);
        }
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
