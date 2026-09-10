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

        ColumnVector fast = compareColumnar(l, r, n);
        if (fast != null) return fast;

        boolean[] out = new boolean[n];
        NullBitmap nulls = new NullBitmap(n);
        boolean leftNumeric = left.type().isNumeric();
        boolean rightNumeric = right.type().isNumeric();
        boolean numeric = leftNumeric && rightNumeric;
        // A .gor file with no ##types pragma types every column but Pos as STRING, so a column
        // holding numbers reaches us as text. When the other operand is a number the user asked
        // for a numeric comparison, so parse the text side rather than comparing "10" to "5"
        // lexicographically. Text that is not a number falls back to a string comparison.
        boolean mixed = !numeric && (leftNumeric || rightNumeric);

        for (int i = 0; i < n; i++) {
            if (l.isNull(i) || r.isNull(i)) {
                nulls.setNull(i);
                continue;
            }
            int cmp;
            if (numeric) {
                cmp = Double.compare(l.getDouble(i), r.getDouble(i));
            } else if (mixed) {
                Double ln = asNumber(l, i, leftNumeric);
                Double rn = asNumber(r, i, rightNumeric);
                cmp = (ln != null && rn != null)
                        ? Double.compare(ln, rn)
                        : l.compareString(i, r, i);
            } else {
                // Through the column rather than through two Strings: an Arrow column orders one
                // buffer against another and allocates nothing.
                cmp = l.compareString(i, r, i);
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

    /**
     * Compares two dense numeric columns as a loop over their arrays, or returns null when the
     * operands are not that shape.
     *
     * This is the common predicate — a numeric column against a literal, or against another
     * numeric column — and in that shape the general path costs two interface calls and a null
     * check per row to read values that are already in an {@code int[]}.
     */
    private ColumnVector compareColumnar(ColumnVector l, ColumnVector r, int n) {
        if (n == 0) return null;

        int[] li = Columnar.denseInts(l);
        if (li != null) {
            if (Columnar.isConstant(r) && right.type() == DataType.INT) {
                return applyInt(li, r.getInt(0), n);
            }
            int[] ri = Columnar.denseInts(r);
            if (ri != null) return applyInt(li, ri, n);
        }

        double[] ld = Columnar.denseDoubles(l);
        if (ld != null) {
            if (Columnar.isConstant(r) && right.type().isNumeric()) {
                return applyDouble(ld, r.getDouble(0), n);
            }
            double[] rd = Columnar.denseDoubles(r);
            if (rd != null) return applyDouble(ld, rd, n);
        }
        return null;
    }

    private ColumnVector applyInt(int[] a, int constant, int n) {
        boolean[] out = new boolean[n];
        switch (op) {
            case EQ -> { for (int i = 0; i < n; i++) out[i] = a[i] == constant; }
            case NE -> { for (int i = 0; i < n; i++) out[i] = a[i] != constant; }
            case LT -> { for (int i = 0; i < n; i++) out[i] = a[i] < constant; }
            case LE -> { for (int i = 0; i < n; i++) out[i] = a[i] <= constant; }
            case GT -> { for (int i = 0; i < n; i++) out[i] = a[i] > constant; }
            case GE -> { for (int i = 0; i < n; i++) out[i] = a[i] >= constant; }
            default -> throw new IllegalStateException("Not a comparison op: " + op);
        }
        return new BooleanColumn(out, new NullBitmap(n));
    }

    private ColumnVector applyInt(int[] a, int[] b, int n) {
        boolean[] out = new boolean[n];
        switch (op) {
            case EQ -> { for (int i = 0; i < n; i++) out[i] = a[i] == b[i]; }
            case NE -> { for (int i = 0; i < n; i++) out[i] = a[i] != b[i]; }
            case LT -> { for (int i = 0; i < n; i++) out[i] = a[i] < b[i]; }
            case LE -> { for (int i = 0; i < n; i++) out[i] = a[i] <= b[i]; }
            case GT -> { for (int i = 0; i < n; i++) out[i] = a[i] > b[i]; }
            case GE -> { for (int i = 0; i < n; i++) out[i] = a[i] >= b[i]; }
            default -> throw new IllegalStateException("Not a comparison op: " + op);
        }
        return new BooleanColumn(out, new NullBitmap(n));
    }

    private ColumnVector applyDouble(double[] a, double constant, int n) {
        boolean[] out = new boolean[n];
        for (int i = 0; i < n; i++) out[i] = matches(Double.compare(a[i], constant));
        return new BooleanColumn(out, new NullBitmap(n));
    }

    private ColumnVector applyDouble(double[] a, double[] b, int n) {
        boolean[] out = new boolean[n];
        for (int i = 0; i < n; i++) out[i] = matches(Double.compare(a[i], b[i]));
        return new BooleanColumn(out, new NullBitmap(n));
    }

    private boolean matches(int cmp) {
        return switch (op) {
            case EQ -> cmp == 0;
            case NE -> cmp != 0;
            case LT -> cmp < 0;
            case LE -> cmp <= 0;
            case GT -> cmp > 0;
            case GE -> cmp >= 0;
            default -> throw new IllegalStateException("Not a comparison op: " + op);
        };
    }

    /** Numeric value of a cell, or null when it is text that does not parse as a number. */
    private static Double asNumber(ColumnVector cv, int row, boolean alreadyNumeric) {
        if (alreadyNumeric) return cv.getDouble(row);
        String s = cv.getString(row);
        if (s == null || s.isEmpty()) return null;
        try {
            return Double.valueOf(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
