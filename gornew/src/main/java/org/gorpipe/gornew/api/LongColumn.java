package org.gorpipe.gornew.api;

/**
 * A LONG column backed by {@code long[]}.
 *
 * LONG values are otherwise carried in a {@link DoubleColumn}, which renders them with a decimal
 * point — {@code 25.0} where old gorpipe writes {@code 25}. Anything that has to emit integral
 * text for a LONG column, such as GROUP's sum over an {@code -ic} column, uses this instead.
 */
public final class LongColumn implements ColumnVector {
    private final long[] values;
    private final NullBitmap nulls;

    public LongColumn(long[] values, NullBitmap nulls) {
        this.values = values;
        this.nulls = nulls;
    }

    public LongColumn(long[] values) {
        this(values, new NullBitmap(values.length));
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
}
