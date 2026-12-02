package org.gorpipe.gornew.api;

public final class DoubleColumn implements ColumnVector {
    private final double[] values;
    private final NullBitmap nulls;

    public DoubleColumn(double[] values, NullBitmap nulls) {
        this.values = values;
        this.nulls = nulls;
    }

    public DoubleColumn(double[] values) {
        this(values, new NullBitmap(values.length));
    }

    /**
     * The backing array.
     *
     * Handed out so an operator can run a typed loop over it instead of calling through this
     * interface once per row. The array is the column's own: read it, do not write it.
     */
    public double[] values() {
        return values;
    }

    /** Whether any cell is null, so a caller can take a branch-free path when none is. */
    public boolean anyNull() {
        return nulls.anyNull();
    }

    /** The bitmap of nulls, for a kernel that can count it faster than a loop can. */
    NullBitmap nulls() {
        return nulls;
    }

    @Override
    public DataType type() {
        return DataType.DOUBLE;
    }

    @Override
    public int size() {
        return values.length;
    }

    @Override
    public boolean isNull(int i) {
        return nulls.isNull(i);
    }

    @Override
    public String getString(int i) {
        return Double.toString(values[i]);
    }

    @Override
    public int getInt(int i) {
        return (int) values[i];
    }

    @Override
    public long getLong(int i) {
        return (long) values[i];
    }

    @Override
    public double getDouble(int i) {
        return values[i];
    }

    @Override
    public boolean getBoolean(int i) {
        throw new UnsupportedOperationException("Double column does not support boolean access");
    }

    @Override
    public boolean mayHaveNulls() {
        return nulls.anyNull();
    }
}
