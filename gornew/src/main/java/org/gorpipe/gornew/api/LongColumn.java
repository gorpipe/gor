package org.gorpipe.gornew.api;

/**
 * A LONG column backed by {@code long[]}.
 *
 * LONG values are otherwise carried in a {@link DoubleColumn}, which renders them with a decimal
 * point — {@code 25.0} where old gorpipe writes {@code 25}. Anything that has to emit integral
 * text for a LONG column, such as GROUP's sum over an {@code -ic} column, uses this instead.
 */
public final class LongColumn implements ColumnVector, NumericArrays {
    private final long[] values;
    private final NullBitmap nulls;

    public LongColumn(long[] values, NullBitmap nulls) {
        this.values = values;
        this.nulls = nulls;
    }

    public LongColumn(long[] values) {
        this(values, new NullBitmap(values.length));
    }

    /**
     * The backing array.
     *
     * Handed out so an operator can run a typed loop over it instead of calling through this
     * interface once per row. The array is the column's own: read it, do not write it.
     */
    public long[] values() {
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
        return DataType.LONG;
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
        return Long.toString(values[i]);
    }

    @Override
    public int getInt(int i) {
        return (int) values[i];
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
        return values[i] != 0;
    }

    @Override
    public boolean mayHaveNulls() {
        return nulls.anyNull();
    }

    private volatile double[] doubles;

    /** Its own array when nothing is empty; otherwise a copy with empty cells as 0. */
    @Override
    public long[] longValues() {
        if (!nulls.anyNull() && values.length == size()) return values;
        long[] a = new long[size()];
        for (int i = 0; i < a.length; i++) a[i] = nulls.isNull(i) ? 0 : values[i];
        return a;
    }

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
