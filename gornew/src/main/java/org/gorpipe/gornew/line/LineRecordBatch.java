package org.gorpipe.gornew.line;

import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.NullBitmap;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.Schema;

import java.util.List;

/**
 * A batch whose rows are lines: every row's fields sit next to each other in one byte block,
 * separated by tabs, exactly as they were read and exactly as they will be written.
 *
 * The columns are views onto that block rather than stores of their own, so the batch and its
 * columns share one array and one set of offsets. Nothing here is off-heap, so closing it does
 * nothing; the method exists because operator code is written for models where it matters.
 */
public final class LineRecordBatch implements RecordBatch {

    private final Schema schema;
    private final List<ColumnVector> columns;
    private final int rowCount;
    final byte[] block;
    final int[] rowStart;
    final int[] ends;
    final NullBitmap nulls;
    final int width;

    LineRecordBatch(Schema schema, byte[] block, int[] rowStart, int[] ends, NullBitmap nulls,
                    int rowCount) {
        this.schema = schema;
        this.block = block;
        this.rowStart = rowStart;
        this.ends = ends;
        this.nulls = nulls;
        this.width = schema.size();
        this.rowCount = rowCount;
        ColumnVector[] cols = new ColumnVector[width];
        for (int c = 0; c < width; c++) {
            cols[c] = new LineColumn(schema.field(c).type(), block, rowStart, ends, nulls,
                    width, c, rowCount);
        }
        this.columns = List.of(cols);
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

    /** Where row {@code r} begins in the block. */
    public int rowStart(int r) {
        return rowStart[r];
    }

    /** Where cell {@code c} of row {@code r} ends in the block; it begins after the previous one's tab. */
    public int cellEnd(int c, int r) {
        return ends[r * width + c];
    }

    /** Where row {@code r} ends — the whole row is one span, tabs included. */
    public int rowEnd(int r) {
        return ends[r * width + width - 1];
    }

    /** Where row {@code r}'s cells after Chrom and Pos begin: its rest, which runs to {@link #rowEnd}. */
    public int restStart(int r) {
        return width <= 2 ? rowEnd(r) : ends[r * width + 1] + 1;
    }

    /** The block every row lives in. */
    public byte[] block() {
        return block;
    }

    @Override
    public void close() {
        // Heap arrays; the collector does the work.
    }
}
