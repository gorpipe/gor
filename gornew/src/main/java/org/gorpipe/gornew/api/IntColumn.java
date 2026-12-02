package org.gorpipe.gornew.api;

public final class IntColumn implements ColumnVector, NumericArrays {
    private final int[] values;
    private final NullBitmap nulls;

    public IntColumn(int[] values, NullBitmap nulls) {
        this.values = values;
        this.nulls = nulls;
    }

    public IntColumn(int[] values) {
        this(values, new NullBitmap(values.length));
    }

    /**
     * The backing array.
     *
     * Handed out so an operator can run a typed loop over it instead of calling through this
     * interface once per row. The array is the column's own: read it, do not write it.
     */
    public int[] values() {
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
        return DataType.INT;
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
        return Integer.toString(values[i]);
    }

    @Override
    public int getInt(int i) {
        return values[i];
    }

    @Override
    public long getLong(int i) {
        return values[i];
    }

    @Override
    public double getDouble(int i) {
        return values[i];
    }

    @Override
    public boolean getBoolean(int i) {
        throw new UnsupportedOperationException("Int column does not support boolean access");
    }

    @Override
    public boolean mayHaveNulls() {
        return nulls.anyNull();
    }

    private volatile long[] longs;
    private volatile double[] doubles;

    /** Widened once; an empty cell is 0, as the old engine reads one as a whole number. */
    @Override
    public long[] longValues() {
        long[] a = longs;
        if (a == null) {
            a = new long[size()];
            for (int i = 0; i < a.length; i++) a[i] = nulls.isNull(i) ? 0 : values[i];
            longs = a;
        }
        return a;
    }

    /** As doubles; an empty cell is NaN, as the old engine reads one as a double. */
    @Override
    public double[] doubleValues() {
        double[] a = doubles;
        if (a == null) {
            a = new double[size()];
            for (int i = 0; i < a.length; i++) a[i] = nulls.isNull(i) ? Double.NaN : values[i];
            doubles = a;
        }
        return a;
    }
}
