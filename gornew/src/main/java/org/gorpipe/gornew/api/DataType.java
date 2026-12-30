package org.gorpipe.gornew.api;

public enum DataType {
    STRING,
    INT,
    LONG,
    DOUBLE,
    BOOLEAN;

    public boolean isNumeric() {
        return this == INT || this == LONG || this == DOUBLE;
    }
}
