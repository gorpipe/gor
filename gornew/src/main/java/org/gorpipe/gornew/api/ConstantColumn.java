package org.gorpipe.gornew.api;

/**
 * A column whose every row holds the same value.
 *
 * Literals in an expression are the same value repeated for the whole batch, so materializing them
 * into an array costs one allocation per batch per literal and buys nothing — {@code where Pos > 100}
 * would allocate a batch-sized array of 100 on every batch. This view answers every row from one
 * stored value instead.
 *
 * Row indexes are not bounds-checked: the value is the same whichever row is asked for, and callers
 * iterate the batch's row count.
 */
public final class ConstantColumn implements ColumnVector {

    private final DataType type;
    private final int size;
    private final boolean isNull;
    private final String stringValue;
    private final long longValue;
    private final double doubleValue;
    private final boolean booleanValue;

    private ConstantColumn(DataType type, int size, boolean isNull, String stringValue,
                           long longValue, double doubleValue, boolean booleanValue) {
        this.type = type;
        this.size = size;
        this.isNull = isNull;
        this.stringValue = stringValue;
        this.longValue = longValue;
        this.doubleValue = doubleValue;
        this.booleanValue = booleanValue;
    }

    public static ConstantColumn ofString(String value, int size) {
        return new ConstantColumn(DataType.STRING, size, value == null, value, 0, 0, false);
    }

    public static ConstantColumn ofInt(int value, int size) {
        return new ConstantColumn(DataType.INT, size, false, null, value, value, value != 0);
    }

    public static ConstantColumn ofLong(long value, int size) {
        return new ConstantColumn(DataType.LONG, size, false, null, value, value, value != 0);
    }

    public static ConstantColumn ofDouble(double value, int size) {
        return new ConstantColumn(DataType.DOUBLE, size, false, null, (long) value, value, value != 0);
    }

    public static ConstantColumn ofBoolean(boolean value, int size) {
        return new ConstantColumn(DataType.BOOLEAN, size, false, null, value ? 1 : 0,
                value ? 1 : 0, value);
    }

    public static ConstantColumn ofNull(DataType type, int size) {
        return new ConstantColumn(type, size, true, null, 0, 0, false);
    }

    @Override
    public DataType type() {
        return type;
    }

    @Override
    public int size() {
        return size;
    }

    @Override
    public boolean isNull(int i) {
        return isNull;
    }

    @Override
    public String getString(int i) {
        if (stringValue != null) return stringValue;
        return switch (type) {
            case STRING -> null;
            case INT -> Integer.toString((int) longValue);
            case LONG -> Long.toString(longValue);
            case DOUBLE -> Double.toString(doubleValue);
            case BOOLEAN -> Boolean.toString(booleanValue);
        };
    }

    @Override
    public int getInt(int i) {
        return (int) longValue;
    }

    @Override
    public long getLong(int i) {
        return longValue;
    }

    @Override
    public double getDouble(int i) {
        return doubleValue;
    }

    @Override
    public boolean getBoolean(int i) {
        return booleanValue;
    }

    @Override
    public boolean mayHaveNulls() {
        return size() > 0 && isNull(0);
    }
}
