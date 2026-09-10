package org.gorpipe.gornew.physical.expr;

import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.DoubleColumn;
import org.gorpipe.gornew.api.IntColumn;
import org.gorpipe.gornew.api.LongColumn;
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

        ColumnVector fast = evaluateColumnar(l, r, n);
        if (fast != null) return fast;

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
        if (type == DataType.LONG) {
            // Without this a LONG result was computed as a double and rendered as one: 42 * 2
            // came out as "84.0" for a column the schema calls LONG.
            long[] out = new long[n];
            for (int i = 0; i < n; i++) {
                if (l.isNull(i) || r.isNull(i)) { nulls.setNull(i); continue; }
                out[i] = applyLong(l.getLong(i), r.getLong(i));
            }
            return new LongColumn(out, nulls);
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
     * Computes over the backing arrays when both operands are dense and of the expected type.
     *
     * {@code calc Score Pos * 2} reads an int column and a literal; through the general path that
     * is two interface calls and two null checks per row around a single multiply.
     */
    private ColumnVector evaluateColumnar(ColumnVector l, ColumnVector r, int n) {
        if (n == 0) return null;
        if (type == DataType.INT) {
            int[] a = Columnar.denseInts(l);
            if (a == null) return null;
            if (Columnar.isConstant(r)) return intResult(a, r.getInt(0), n);
            int[] b = Columnar.denseInts(r);
            return b == null ? null : intResult(a, b, n);
        }
        if (type == DataType.LONG) {
            long[] a = Columnar.denseLongs(l);
            if (a == null) return null;
            if (Columnar.isConstant(r) && r.type().isNumeric()) {
                return longResult(a, r.getLong(0), n);
            }
            long[] b = Columnar.denseLongs(r);
            return b == null ? null : longResult(a, b, n);
        }
        if (type == DataType.DOUBLE) {
            double[] a = Columnar.denseDoubles(l);
            if (a == null) return null;
            if (Columnar.isConstant(r) && r.type().isNumeric()) {
                return doubleResult(a, r.getDouble(0), n);
            }
            double[] b = Columnar.denseDoubles(r);
            return b == null ? null : doubleResult(a, b, n);
        }
        return null;
    }

    private ColumnVector intResult(int[] a, int constant, int n) {
        int[] out = new int[n];
        for (int i = 0; i < n; i++) out[i] = applyInt(a[i], constant);
        return new IntColumn(out, new NullBitmap(n));
    }

    private ColumnVector intResult(int[] a, int[] b, int n) {
        int[] out = new int[n];
        for (int i = 0; i < n; i++) out[i] = applyInt(a[i], b[i]);
        return new IntColumn(out, new NullBitmap(n));
    }

    private ColumnVector longResult(long[] a, long constant, int n) {
        long[] out = new long[n];
        for (int i = 0; i < n; i++) out[i] = applyLong(a[i], constant);
        return new LongColumn(out, new NullBitmap(n));
    }

    private ColumnVector longResult(long[] a, long[] b, int n) {
        long[] out = new long[n];
        for (int i = 0; i < n; i++) out[i] = applyLong(a[i], b[i]);
        return new LongColumn(out, new NullBitmap(n));
    }

    private ColumnVector doubleResult(double[] a, double constant, int n) {
        double[] out = new double[n];
        for (int i = 0; i < n; i++) out[i] = applyDouble(a[i], constant);
        return new DoubleColumn(out, new NullBitmap(n));
    }

    private ColumnVector doubleResult(double[] a, double[] b, int n) {
        double[] out = new double[n];
        for (int i = 0; i < n; i++) out[i] = applyDouble(a[i], b[i]);
        return new DoubleColumn(out, new NullBitmap(n));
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

    private long applyLong(long a, long b) {
        return switch (op) {
            case ADD -> a + b;
            case SUB -> a - b;
            case MUL -> a * b;
            case DIV -> a / b;
            case MOD -> a % b;
            default -> throw new IllegalStateException();
        };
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
