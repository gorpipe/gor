package org.gorpipe.gornew.api;

public final class IntColumn implements ColumnVector {
    private final int[] values;
    private final NullBitmap nulls;

    public IntColumn(int[] values, NullBitmap nulls) {
        this.values = values;
        this.nulls = nulls;
    }

    public IntColumn(int[] values) {
        this(values, new NullBitmap(values.length));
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
}
