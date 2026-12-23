package org.gorpipe.gornew.physical;

import org.gorpipe.gornew.api.LinesBatch;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.line.LineRecordBatch;

/**
 * Rows a batch keeps as whole lines, every column in place and tab-separated: line batches, and
 * heap and Arrow batches read from text that nothing has rewritten ({@link LinesBatch}). An operator that moves such rows can
 * move their bytes rather than their cells.
 */
final class LineRows {

    private LineRows() {}

    /** Whether the batch keeps its rows as lines. */
    static boolean has(RecordBatch b) {
        return b instanceof LineRecordBatch || b instanceof LinesBatch h && h.hasLines();
    }

    /** The block the rows live in; only for a batch that {@link #has} lines. */
    static byte[] block(RecordBatch b) {
        return b instanceof LineRecordBatch l ? l.block() : ((LinesBatch) b).lines();
    }

    static int rowStart(RecordBatch b, int r) {
        return b instanceof LineRecordBatch l ? l.rowStart(r) : ((LinesBatch) b).rowStart(r);
    }

    /** Where cell {@code c} of row {@code r} ends; the next begins one tab later. */
    static int cellEnd(RecordBatch b, int c, int r) {
        return b instanceof LineRecordBatch l ? l.cellEnd(c, r) : ((LinesBatch) b).cellEnd(c, r);
    }
}
