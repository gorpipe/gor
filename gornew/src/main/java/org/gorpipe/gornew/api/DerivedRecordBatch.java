package org.gorpipe.gornew.api;

import java.util.List;

/**
 * A batch that shares vectors with another batch and keeps it alive.
 *
 * Operators that reshape without copying — projection picking a subset of columns, a limit
 * truncating a row count — return one of these so the source batch is released exactly once, when
 * the derived batch is closed. Without it, an operator would have to choose between leaking the
 * source under Arrow and freeing buffers its own output still points at.
 */
public final class DerivedRecordBatch implements RecordBatch {

    private final Schema schema;
    private final List<ColumnVector> columns;
    private final int rowCount;
    private final List<RecordBatch> parents;
    private boolean closed;

    private DerivedRecordBatch(Schema schema, List<ColumnVector> columns, int rowCount,
                               List<RecordBatch> parents) {
        if (columns.size() != schema.size()) {
            throw new IllegalArgumentException(
                    "Schema has " + schema.size() + " fields but batch has " + columns.size() + " columns");
        }
        this.schema = schema;
        this.columns = List.copyOf(columns);
        this.rowCount = rowCount;
        this.parents = List.copyOf(parents);
    }

    /** Takes ownership of {@code parent}; closing the result closes it. */
    public static RecordBatch of(Schema schema, List<ColumnVector> columns, int rowCount, RecordBatch parent) {
        return new DerivedRecordBatch(schema, columns, rowCount, List.of(parent));
    }

    /**
     * Columns drawn from several batches — an input's and the values a step made for it — taking
     * ownership of all of them; closing the result closes each.
     */
    public static RecordBatch of(Schema schema, List<ColumnVector> columns, int rowCount,
                                 List<RecordBatch> parents) {
        return new DerivedRecordBatch(schema, columns, rowCount, parents);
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

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        RuntimeException first = null;
        for (RecordBatch p : parents) {
            try {
                p.close();
            } catch (RuntimeException e) {
                if (first == null) first = e;
            }
        }
        if (first != null) throw first;
    }
}
