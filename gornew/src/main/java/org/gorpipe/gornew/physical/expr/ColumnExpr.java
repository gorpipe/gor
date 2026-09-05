package org.gorpipe.gornew.physical.expr;

import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.physical.PhysicalExpr;

public record ColumnExpr(int index, DataType type) implements PhysicalExpr {

    @Override
    public ColumnVector evaluate(RecordBatch batch) {
        return batch.column(index);
    }
}
