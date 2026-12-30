package org.gorpipe.gornew.logical;

import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.Schema;

public record Literal(Object value, DataType type) implements LogicalExpr {

    public static Literal ofString(String s) {
        return new Literal(s, DataType.STRING);
    }

    public static Literal ofInt(int v) {
        return new Literal(v, DataType.INT);
    }

    public static Literal ofLong(long v) {
        return new Literal(v, DataType.LONG);
    }

    public static Literal ofDouble(double v) {
        return new Literal(v, DataType.DOUBLE);
    }

    public static Literal ofBoolean(boolean v) {
        return new Literal(v, DataType.BOOLEAN);
    }

    @Override
    public DataType resolveType(Schema input) {
        return type;
    }

    @Override
    public String toString() {
        return type == DataType.STRING ? "'" + value + "'" : String.valueOf(value);
    }
}
