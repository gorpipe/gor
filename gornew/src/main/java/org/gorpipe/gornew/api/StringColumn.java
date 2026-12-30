package org.gorpipe.gornew.api;

public final class StringColumn implements ColumnVector {
    private final String[] values;
    private final NullBitmap nulls;

    public StringColumn(String[] values, NullBitmap nulls) {
        this.values = values;
        this.nulls = nulls;
    }

    public StringColumn(String[] values) {
        this(values, new NullBitmap(values.length));
    }

    /** The bitmap of nulls, for a kernel that can count it faster than a loop can. */
    NullBitmap nulls() {
        return nulls;
    }

    @Override
    public DataType type() {
        return DataType.STRING;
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
        return values[i];
    }

    @Override
    public int charLength(int i) {
        String s = values[i];
        return s == null ? 0 : s.length();
    }

    @Override
    public int getInt(int i) {
        return Integer.parseInt(values[i]);
    }

    @Override
    public long getLong(int i) {
        return Long.parseLong(values[i]);
    }

    @Override
    public double getDouble(int i) {
        return Double.parseDouble(values[i]);
    }

    @Override
    public boolean getBoolean(int i) {
        return Boolean.parseBoolean(values[i]);
    }

    @Override
    public boolean mayHaveNulls() {
        return nulls.anyNull();
    }
}
