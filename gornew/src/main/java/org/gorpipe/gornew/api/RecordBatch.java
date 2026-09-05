package org.gorpipe.gornew.api;

import java.util.List;

public record RecordBatch(Schema schema, List<ColumnVector> columns, int rowCount) {

    public RecordBatch {
        if (columns.size() != schema.size()) {
            throw new IllegalArgumentException(
                    "Schema has " + schema.size() + " fields but batch has " + columns.size() + " columns");
        }
        columns = List.copyOf(columns);
    }

    public ColumnVector column(int i) {
        return columns.get(i);
    }

    public ColumnVector column(String name) {
        int i = schema.indexOf(name);
        if (i < 0) throw new IllegalArgumentException("No column '" + name + "' in schema");
        return columns.get(i);
    }
}
