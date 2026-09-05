package org.gorpipe.gornew.api;

public interface ColumnVector {
    DataType type();

    int size();

    boolean isNull(int i);

    String getString(int i);

    int getInt(int i);

    long getLong(int i);

    double getDouble(int i);

    boolean getBoolean(int i);
}
