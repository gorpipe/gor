package org.gorpipe.gornew.physical.expr;

import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.DoubleColumn;
import org.gorpipe.gornew.api.IntColumn;
import org.gorpipe.gornew.api.LongColumn;
import org.gorpipe.gornew.api.NullBitmap;
import org.gorpipe.gornew.api.NumericArrays;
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
        fast = evaluateArrays(l, r, n);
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

    /**
     * Computes over the operands' numbers as arrays — any column that can hand its values over
     * as one, a text column parsed once among them — when neither has an empty cell, or both read
     * empty cells the way old gorpipe does (0, NaN), which {@link NumericArrays} already bakes in.
     *
     * One loop per operator, so each is a plain loop over arrays the JIT can vectorise.
     */
    private static boolean fitInts(long[] values, int n) {
        for (int i = 0; i < n; i++) {
            if (values[i] != (int) values[i]) return false;
        }
        return true;
    }

    private ColumnVector evaluateArrays(ColumnVector l, ColumnVector r, int n) {
        if (n == 0) return null;
        boolean constant = Columnar.isConstant(r) && r.type().isNumeric();
        if (type == DataType.INT || type == DataType.LONG) {
            long[] a = longs(l, n);
            if (a == null) return null;
            // An INT operand is read here as a long, so one held as text past an int's range
            // would be added as the wider number and the sum cut to an int: a different number.
            // The general path reads it as an int, which fails on it as every other reader does.
            if (type == DataType.INT && !fitInts(a, n)) return null;
            long[] out = new long[n];
            if (constant) {
                longLoop(a, r.getLong(0), out, n);
            } else {
                long[] b = longs(r, n);
                if (b == null) return null;
                if (type == DataType.INT && !fitInts(b, n)) return null;
                longLoop(a, b, out, n);
            }
            if (type == DataType.LONG) return new LongColumn(out, new NullBitmap(n));
            int[] ints = new int[n];
            for (int i = 0; i < n; i++) ints[i] = (int) out[i];
            return new IntColumn(ints, new NullBitmap(n));
        }
        if (type == DataType.DOUBLE) {
            double[] a = doubles(l, n);
            if (a == null) return null;
            double[] out = new double[n];
            if (constant) {
                doubleLoop(a, r.getDouble(0), out, n);
            } else {
                double[] b = doubles(r, n);
                if (b == null) return null;
                doubleLoop(a, b, out, n);
            }
            return new DoubleColumn(out, new NullBitmap(n));
        }
        return null;
    }

    private static long[] longs(ColumnVector v, int n) {
        if (v.mayHaveNulls() || !v.type().isNumeric()
                || !(v instanceof NumericArrays na)) return null;
        long[] a = na.longValues();
        return a != null && a.length >= n ? a : null;
    }

    private static double[] doubles(ColumnVector v, int n) {
        if (v.mayHaveNulls() || !v.type().isNumeric()
                || !(v instanceof NumericArrays na)) return null;
        double[] a = na.doubleValues();
        return a != null && a.length >= n ? a : null;
    }

    private void longLoop(long[] a, long k, long[] out, int n) {
        switch (op) {
            case ADD -> { for (int i = 0; i < n; i++) out[i] = a[i] + k; }
            case SUB -> { for (int i = 0; i < n; i++) out[i] = a[i] - k; }
            case MUL -> { for (int i = 0; i < n; i++) out[i] = a[i] * k; }
            case DIV -> { for (int i = 0; i < n; i++) out[i] = a[i] / k; }
            case MOD -> { for (int i = 0; i < n; i++) out[i] = a[i] % k; }
            default -> throw new IllegalStateException();
        }
    }

    private void longLoop(long[] a, long[] b, long[] out, int n) {
        switch (op) {
            case ADD -> { for (int i = 0; i < n; i++) out[i] = a[i] + b[i]; }
            case SUB -> { for (int i = 0; i < n; i++) out[i] = a[i] - b[i]; }
            case MUL -> { for (int i = 0; i < n; i++) out[i] = a[i] * b[i]; }
            case DIV -> { for (int i = 0; i < n; i++) out[i] = a[i] / b[i]; }
            case MOD -> { for (int i = 0; i < n; i++) out[i] = a[i] % b[i]; }
            default -> throw new IllegalStateException();
        }
    }

    private void doubleLoop(double[] a, double k, double[] out, int n) {
        switch (op) {
            case ADD -> { for (int i = 0; i < n; i++) out[i] = a[i] + k; }
            case SUB -> { for (int i = 0; i < n; i++) out[i] = a[i] - k; }
            case MUL -> { for (int i = 0; i < n; i++) out[i] = a[i] * k; }
            case DIV -> { for (int i = 0; i < n; i++) out[i] = a[i] / k; }
            case MOD -> { for (int i = 0; i < n; i++) out[i] = a[i] % k; }
            default -> throw new IllegalStateException();
        }
    }

    private void doubleLoop(double[] a, double[] b, double[] out, int n) {
        switch (op) {
            case ADD -> { for (int i = 0; i < n; i++) out[i] = a[i] + b[i]; }
            case SUB -> { for (int i = 0; i < n; i++) out[i] = a[i] - b[i]; }
            case MUL -> { for (int i = 0; i < n; i++) out[i] = a[i] * b[i]; }
            case DIV -> { for (int i = 0; i < n; i++) out[i] = a[i] / b[i]; }
            case MOD -> { for (int i = 0; i < n; i++) out[i] = a[i] % b[i]; }
            default -> throw new IllegalStateException();
        }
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
