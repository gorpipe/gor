package org.gorpipe.gornew.arrow;

import org.apache.arrow.vector.FieldVector;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.Schema;

import java.util.List;

/**
 * A batch whose columns live in Arrow buffers.
 *
 * Arrow memory is off-heap and reference counted, so {@link #close()} genuinely frees things here:
 * it closes the vectors this batch owns and, when the batch was derived from another, releases the
 * parent that owns the rest. A batch may own some of its vectors and borrow others — that is what
 * happens when an operator adds a computed column to columns it is passing through.
 */
public final class ArrowRecordBatch implements RecordBatch {

    private final Schema schema;
    private final List<ColumnVector> columns;
    private final int rowCount;
    private final List<FieldVector> owned;
    private final RecordBatch parent;
    private boolean closed;

    ArrowRecordBatch(Schema schema, List<ColumnVector> columns, int rowCount,
                     List<FieldVector> owned, RecordBatch parent) {
        if (columns.size() != schema.size()) {
            throw new IllegalArgumentException(
                    "Schema has " + schema.size() + " fields but batch has " + columns.size() + " columns");
        }
        this.schema = schema;
        this.columns = List.copyOf(columns);
        this.rowCount = rowCount;
        this.owned = List.copyOf(owned);
        this.parent = parent;
    }

    @Override
    public Schema schema() {
        return schema;
    }

    @Override
    public List<ColumnVector> columns() {
        return columns;
    }

    @Override
    public int rowCount() {
        return rowCount;
    }

    /**
     * The batch's own vectors, one per column in column order, or null when it does not hold its
     * columns that way — a view borrowing from another batch, or one projected or reordered.
     */
    List<FieldVector> ownVectors() {
        return parent == null && owned.size() == columns.size() ? owned : null;
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        // Free our own buffers first, then let go of whatever we borrowed from.
        for (FieldVector v : owned) {
            v.close();
        }
        if (parent != null) parent.close();
    }
}
