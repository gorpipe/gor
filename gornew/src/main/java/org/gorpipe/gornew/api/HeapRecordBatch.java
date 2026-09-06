package org.gorpipe.gornew.api;

import java.util.List;

/**
 * The default batch: column vectors backed by Java arrays on the heap.
 *
 * Nothing needs releasing, so {@link #close()} does nothing — the batch stays readable afterwards.
 * Code must not rely on that: under Arrow the same call frees the buffers.
 */
public record HeapRecordBatch(Schema schema, List<ColumnVector> columns, int rowCount)
        implements RecordBatch {

    public HeapRecordBatch {
        if (columns.size() != schema.size()) {
            throw new IllegalArgumentException(
                    "Schema has " + schema.size() + " fields but batch has " + columns.size() + " columns");
        }
        columns = List.copyOf(columns);
    }

    @Override
    public ColumnVector column(int i) {
        return columns.get(i);
    }

    @Override
    public ColumnVector column(String name) {
        int i = schema.indexOf(name);
        if (i < 0) throw new IllegalArgumentException("No column '" + name + "' in schema");
        return columns.get(i);
    }

    @Override
    public void close() {
        // Heap buffers are reclaimed by the GC.
    }
}
