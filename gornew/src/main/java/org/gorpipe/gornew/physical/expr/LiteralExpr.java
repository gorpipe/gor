package org.gorpipe.gornew.physical.expr;

import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.ConstantColumn;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.physical.PhysicalExpr;

public record LiteralExpr(Object value, DataType type) implements PhysicalExpr {

    @Override
    public ColumnVector evaluate(RecordBatch batch) {
        // A literal is one value repeated across the batch, so it is served from a constant view
        // rather than filled into a batch-sized array on every batch.
        int n = batch.rowCount();
        if (value == null) return ConstantColumn.ofNull(type, n);
        return switch (type) {
            case STRING -> ConstantColumn.ofString((String) value, n);
            case INT -> ConstantColumn.ofInt(((Number) value).intValue(), n);
            case LONG -> ConstantColumn.ofLong(((Number) value).longValue(), n);
            case DOUBLE -> ConstantColumn.ofDouble(((Number) value).doubleValue(), n);
            case BOOLEAN -> ConstantColumn.ofBoolean((Boolean) value, n);
        };
    }
}
