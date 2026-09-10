package org.gorpipe.gornew.physical;

import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.RecordBatch;

public interface PhysicalExpr {

    /**
     * Evaluates with the row model's filter kernel available.
     *
     * Expressions are handed a batch, not the execution context, so a comparison cannot ask the
     * model for a kernel itself. The operator resolves one and passes it down; everything that is
     * not a comparison ignores it, and the nodes that combine comparisons forward it.
     */
    default ColumnVector evaluate(RecordBatch batch, org.gorpipe.gornew.api.kernels.FilterKernel filter) {
        return evaluate(batch);
    }
    DataType type();

    ColumnVector evaluate(RecordBatch batch);
}
