package org.gorpipe.gornew.physical;

import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.RecordBatch;

public interface PhysicalExpr {
    DataType type();

    ColumnVector evaluate(RecordBatch batch);
}
