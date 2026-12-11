package org.gorpipe.gornew.physical.expr;

import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.physical.PhysicalExpr;

public record ColumnExpr(int index, DataType type) implements PhysicalExpr {

    @Override
    public ColumnVector evaluate(RecordBatch batch) {
        // As the old engine reads it: an empty cell is 0, NaN or empty text, never a null.
        return EmptyAsValueColumn.of(batch.column(index));
    }
}
