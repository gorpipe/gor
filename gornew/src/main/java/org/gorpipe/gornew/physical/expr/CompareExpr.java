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
                        : l.getString(i).compareTo(r.getString(i));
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
