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

    @Override
    public String getString(int i) {
        if (inner.isNull(i)) return "";
        String s = inner.getString(i);
        return s == null ? "" : s;
    }

    @Override
    public void appendTo(StringBuilder sb, int i) {
        if (!inner.isNull(i)) inner.appendTo(sb, i);
    }

    @Override
    public int compareString(int i, ColumnVector other, int otherRow) {
        if (inner.isNull(i) || other.isNull(otherRow)) {
            return getString(i).compareTo(other.isNull(otherRow) ? "" : other.getString(otherRow));
        }
        return inner.compareString(i, other, otherRow);
    }

    @Override
    public int charLength(int i) {
        return inner.isNull(i) ? 0 : inner.charLength(i);
    }

    @Override
    public void appendRangeTo(StringBuilder sb, int i, int from, int to) {
        if (!inner.isNull(i)) inner.appendRangeTo(sb, i, from, to);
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
        return inner.isNull(i) ? 0 : inner.byteLength(i);
    }

    @Override
    public int copyBytes(int i, byte[] dst, int at) {
        return inner.isNull(i) ? 0 : inner.copyBytes(i, dst, at);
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
