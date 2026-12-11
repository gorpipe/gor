package org.gorpipe.gornew.api;

import java.util.List;

/**
 * The default batch: column vectors backed by Java arrays on the heap.
 *
 * A batch read from text as whole lines keeps them: {@code lines} holds every row as it was read,
 * cells and tabs, row {@code r} from {@code rowStarts[r]} to {@code rowEnds[r]}, and each column
 * is a view onto its cells there. Such a batch can be copied and written a row at a time. Any
 * other has no lines (null).
 *
 * Nothing needs releasing, so {@link #close()} does nothing — the batch stays readable afterwards.
 * Code must not rely on that: under Arrow the same call frees the buffers.
 */
public record HeapRecordBatch(Schema schema, List<ColumnVector> columns, int rowCount,
                              byte[] lines, int[] rowStarts, int[] rowEnds)
        implements LinesBatch {

    public HeapRecordBatch(Schema schema, List<ColumnVector> columns, int rowCount) {
        this(schema, columns, rowCount, null, null, null);
    }

    @Override
    public boolean hasLines() {
        return lines != null;
    }

    @Override
    public int rowStart(int r) {
        return rowStarts[r];
    }

    @Override
    public int rowEnd(int r) {
        return rowEnds[r];
    }

    @Override
    public int cellEnd(int c, int r) {
        return ((TextColumn) columns.get(c)).endOf(r);
    }

    /**
     * Where row {@code r}'s cells after Chrom and Pos begin in {@link #lines}; the rest runs to
     * {@code rowEnds[r]}. Only for a batch that {@link #hasLines}.
     */
    public int restStart(int r) {
        return columns.size() <= 2 ? rowEnds[r] : ((TextColumn) columns.get(1)).endOf(r) + 1;
    }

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
