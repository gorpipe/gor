package org.gorpipe.gornew.physical.expr;

import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;

/**
 * A column as an expression reads it: with no nulls, every empty cell read the way the old engine
 * reads an empty cell.
 *
 * The old engine has no nulls. An empty cell is text, and anything that wants a number from it
 * parses that empty text: 0 in an integer column, NaN in a floating-point one, and the empty
 * string where text is wanted. gornew holds empty cells as nulls, and its expressions used to let
 * a null spread — a comparison with one was null, and a filter dropped the row — so
 * {@code where Count < 500} lost every row with no Count, and {@code Num + 1} on an empty Num was
 * empty rather than 1. Reading through this view, an expression sees what the old engine sees.
 *
 * Only an expression's view of a column is changed. The column itself still says which cells are
 * empty, and whatever writes it out writes them as empty; GROUP's aggregates, which skip empty
 * cells exactly as the old engine's do, read the column and not this.
 */
final class EmptyAsValueColumn implements ColumnVector, org.gorpipe.gornew.api.NumericArrays {

    private final ColumnVector inner;

    private EmptyAsValueColumn(ColumnVector inner) {
        this.inner = inner;
    }

    /** The column itself when it has no empty cells, which keeps the kernels' fast paths. */
    static ColumnVector of(ColumnVector column) {
        return column.mayHaveNulls() ? new EmptyAsValueColumn(column) : column;
    }

    @Override
    public DataType type() {
        return inner.type();
    }

    @Override
    public int size() {
        return inner.size();
    }

    @Override
    public boolean isNull(int i) {
        return false;
    }

    @Override
    public boolean mayHaveNulls() {
        return false;
    }

    /**
     * How an empty cell reads as a value of the column's type: what {@code calc N Num} writes for
     * an empty Num. The old engine reads the cell as the expression's type and writes that value —
     * 0 for a whole number, NaN for a decimal — and only text stays empty.
     */
    private String emptyText() {
        return switch (inner.type()) {
            case INT, LONG -> "0";
            case DOUBLE -> "NaN";
            default -> "";
        };
    }

    @Override
    public String getString(int i) {
        if (inner.isNull(i)) return emptyText();
        String s = inner.getString(i);
        return s == null ? "" : s;
    }

    @Override
    public void appendTo(StringBuilder sb, int i) {
        if (inner.isNull(i)) sb.append(emptyText());
        else inner.appendTo(sb, i);
    }

    /** As text an empty cell is still empty, whatever the column's type. */
    @Override
    public int compareString(int i, ColumnVector other, int otherRow) {
        if (inner.isNull(i) || other.isNull(otherRow)) {
            String mine = inner.isNull(i) ? "" : inner.getString(i);
            return mine.compareTo(other.isNull(otherRow) ? "" : other.getString(otherRow));
        }
        return inner.compareString(i, other, otherRow);
    }

    @Override
    public int charLength(int i) {
        return inner.isNull(i) ? emptyText().length() : inner.charLength(i);
    }

    @Override
    public void appendRangeTo(StringBuilder sb, int i, int from, int to) {
        if (inner.isNull(i)) {
            String e = emptyText();
            sb.append(e, Math.max(0, from), Math.min(e.length(), to));
        } else {
            inner.appendRangeTo(sb, i, from, to);
        }
    }

    @Override
    public int getInt(int i) {
        return inner.isNull(i) ? 0 : inner.getInt(i);
    }

    @Override
    public long getLong(int i) {
        return inner.isNull(i) ? 0 : inner.getLong(i);
    }

    /**
     * An empty cell read as a floating-point number is NaN — in a whole-number column too.
     *
     * The old engine's value for an empty cell depends on how it is read, not on the column: as
     * an integer it parses to 0, as a double to NaN. So {@code Num + 1} on an empty Num is 1, while
     * {@code Num + Frac} and {@code Num < Frac} see NaN, as the old engine's do.
     */
    @Override
    public double getDouble(int i) {
        return inner.isNull(i) ? Double.NaN : inner.getDouble(i);
    }

    @Override
    public boolean getBoolean(int i) {
        return !inner.isNull(i) && inner.getBoolean(i);
    }

    @Override
    public boolean holdsText() {
        return inner.holdsText();
    }

    @Override
    public int byteLength(int i) {
        return inner.isNull(i) ? emptyText().length() : inner.byteLength(i);
    }

    @Override
    public int copyBytes(int i, byte[] dst, int at) {
        if (!inner.isNull(i)) return inner.copyBytes(i, dst, at);
        String e = emptyText();
        for (int k = 0; k < e.length(); k++) dst[at + k] = (byte) e.charAt(k);
        return e.length();
    }

    /** The inner column's arrays, which read empty cells exactly as this view does. */
    @Override
    public long[] longValues() {
        return inner instanceof org.gorpipe.gornew.api.NumericArrays na ? na.longValues() : null;
    }

    @Override
    public double[] doubleValues() {
        return inner instanceof org.gorpipe.gornew.api.NumericArrays na ? na.doubleValues() : null;
    }
}
