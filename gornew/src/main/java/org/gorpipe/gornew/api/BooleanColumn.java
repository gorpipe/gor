package org.gorpipe.gornew.api;

public final class BooleanColumn implements ColumnVector {
    private final boolean[] values;
    private final NullBitmap nulls;

    public BooleanColumn(boolean[] values, NullBitmap nulls) {
        this.values = values;
        this.nulls = nulls;
    }

    public BooleanColumn(boolean[] values) {
        this(values, new NullBitmap(values.length));
    }

    /** The bitmap of nulls, for a kernel that can count it faster than a loop can. */
    NullBitmap nulls() {
        return nulls;
    }

    @Override
    public DataType type() {
        return DataType.BOOLEAN;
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
        return Boolean.toString(values[i]);
    }

    @Override
    public int getInt(int i) {
        return values[i] ? 1 : 0;
    }

    @Override
    public long getLong(int i) {
        return values[i] ? 1L : 0L;
    }

    @Override
    public double getDouble(int i) {
        return values[i] ? 1.0 : 0.0;
    }

    @Override
    public boolean getBoolean(int i) {
        return values[i];
    }

    @Override
    public boolean mayHaveNulls() {
        return nulls.anyNull();
    }
}
