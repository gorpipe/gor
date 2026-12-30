package org.gorpipe.gornew.physical.expr;

import org.gorpipe.gornew.api.BooleanColumn;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.ConstantColumn;
import org.gorpipe.gornew.api.NullBitmap;
import org.gorpipe.gornew.api.kernels.CompareOp;
import org.gorpipe.gornew.api.kernels.FilterKernel;
import org.gorpipe.gornew.api.kernels.Kernels;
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
        return evaluate(batch, Kernels.genericFilter());
    }

    @Override
    public ColumnVector evaluate(RecordBatch batch, FilterKernel filter) {
        ColumnVector l = left.evaluate(batch, filter);
        ColumnVector r = right.evaluate(batch, filter);
        int n = batch.rowCount();

        ColumnVector fast = viaKernel(l, r, n, filter);
        if (fast != null) return fast;

        boolean[] out = new boolean[n];
        NullBitmap nulls = new NullBitmap(n);
        boolean leftNumeric = left.type().isNumeric();
        boolean rightNumeric = right.type().isNumeric();
        boolean numeric = leftNumeric && rightNumeric;
        boolean integral = numeric && isIntegral(left.type()) && isIntegral(right.type());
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
            if (integral) {
                // Whole numbers compare as whole numbers, which is also how an empty cell reads
                // as 0 here rather than as NaN.
                out[i] = kernelOpOf(op).matches(java.lang.Long.compare(l.getLong(i), r.getLong(i)));
                continue;
            }
            if (numeric) {
                // Compared with the language's own operators, as the old engine compares: NaN —
                // an empty floating-point cell — satisfies nothing but "not equal".
                out[i] = kernelOpOf(op).test(l.getDouble(i), r.getDouble(i));
                continue;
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
     * Hands the comparison to the model's kernel when the operands are a shape it can take.
     *
     * The shapes worth handing over are a numeric column against a literal and two numeric columns
     * row for row — the predicates queries are actually made of — plus a text column against a
     * literal, where the alternative is a String per row under any model that does not hold
     * Strings. Anything else, including a mix of text and number, stays on the general path with
     * its loose typing.
     *
     * These used to be hand-written here against the heap model's concrete column classes, which
     * meant only that model ever got them.
     */
    private ColumnVector viaKernel(ColumnVector l, ColumnVector r, int n, FilterKernel filter) {
        if (n == 0) return null;
        CompareOp kernelOp = opFor(op);
        if (kernelOp == null) return null;

        boolean[] out = new boolean[n];
        NullBitmap nulls = new NullBitmap(n);

        if (left.type().isNumeric()) {
            if (isConstant(r) && right.type().isNumeric()) {
                if (r.isNull(0)) return null; // a null constant makes every row null
                return filter.compareToConstant(l, kernelOp, r.getDouble(0), 0, n, out, nulls)
                        ? new BooleanColumn(out, nulls) : null;
            }
            if (right.type().isNumeric()) {
                return filter.compareColumns(l, kernelOp, r, 0, n, out, nulls)
                        ? new BooleanColumn(out, nulls) : null;
            }
            return null;
        }
        if (left.type() == DataType.STRING && right.type() == DataType.STRING && isConstant(r)) {
            if (r.isNull(0)) return null;
            return filter.compareToText(l, kernelOp, r.getString(0), 0, n, out, nulls)
                    ? new BooleanColumn(out, nulls) : null;
        }
        return null;
    }

    /** True when every row of the column holds the same non-null value — a literal, typically. */
    private static boolean isConstant(ColumnVector v) {
        return v instanceof ConstantColumn && v.size() > 0;
    }

    private static boolean isIntegral(DataType t) {
        return t == DataType.INT || t == DataType.LONG;
    }

    private static CompareOp kernelOpOf(BinaryOp op) {
        CompareOp k = opFor(op);
        if (k == null) throw new IllegalStateException("Not a comparison op: " + op);
        return k;
    }

    private static CompareOp opFor(BinaryOp op) {
        return switch (op) {
            case EQ -> CompareOp.EQ;
            case NE -> CompareOp.NE;
            case LT -> CompareOp.LT;
            case LE -> CompareOp.LE;
            case GT -> CompareOp.GT;
            case GE -> CompareOp.GE;
            default -> null;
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
