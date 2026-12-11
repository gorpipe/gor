package org.gorpipe.gornew.arrow;

import org.apache.arrow.vector.FieldVector;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.LinesBatch;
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
 *
 * A batch read from text may keep the lines it was read as instead ({@link LineLayout}): its
 * columns are then laid out as vectors only when something reads them as vectors, and those
 * vectors are this batch's, freed with it.
 */
public final class ArrowRecordBatch implements LinesBatch {

    private final Schema schema;
    private final List<ColumnVector> columns;
    private final int rowCount;
    private final List<FieldVector> owned;
    private final RecordBatch parent;
    /** The lines the batch was read as, when it keeps them; else null. */
    private final LineLayout lines;
    private boolean closed;

    ArrowRecordBatch(Schema schema, List<ColumnVector> columns, int rowCount,
                     List<FieldVector> owned, RecordBatch parent) {
        this(schema, columns, rowCount, owned, parent, null);
    }

    /** A batch that keeps its rows as lines, its columns views onto them. */
    ArrowRecordBatch(Schema schema, List<ColumnVector> columns, int rowCount, LineLayout lines) {
        this(schema, columns, rowCount, List.of(), null, lines);
    }

    private ArrowRecordBatch(Schema schema, List<ColumnVector> columns, int rowCount,
                             List<FieldVector> owned, RecordBatch parent, LineLayout lines) {
        if (columns.size() != schema.size()) {
            throw new IllegalArgumentException(
                    "Schema has " + schema.size() + " fields but batch has " + columns.size() + " columns");
        }
        this.schema = schema;
        this.columns = List.copyOf(columns);
        this.rowCount = rowCount;
        this.owned = List.copyOf(owned);
        this.parent = parent;
        this.lines = lines;
    }

    @Override
    public boolean hasLines() {
        return lines != null;
    }

    @Override
    public byte[] lines() {
        return lines.block;
    }

    @Override
    public int rowStart(int r) {
        return lines.rowStart[r];
    }

    @Override
    public int rowEnd(int r) {
        return lines.cellEnd[lines.cellEnd.length - 1][r];
    }

    @Override
    public int cellEnd(int c, int r) {
        return lines.cellEnd[c][r];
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
     * The batch's own vectors, one per column in column order — laid out now, for a batch that
     * kept its lines — or null when it does not hold its columns that way: a view borrowing from
     * another batch, or one projected or reordered.
     */
    List<FieldVector> ownVectors() {
        if (lines != null) return lines.all();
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
        if (lines != null) lines.close();
        if (parent != null) parent.close();
    }
}
