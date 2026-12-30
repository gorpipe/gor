package org.gorpipe.gornew.logical;

import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.Schema;

public record Column(String name) implements LogicalExpr {

    @Override
    public DataType resolveType(Schema input) {
        int i = input.indexOf(name);
        if (i < 0) throw new IllegalArgumentException("Unknown column '" + name + "'");
        return input.field(i).type();
    }

    @Override
    public String toString() {
        return name;
    }
}
