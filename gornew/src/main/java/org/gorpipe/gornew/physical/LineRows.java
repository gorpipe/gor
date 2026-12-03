package org.gorpipe.gornew.physical;

import org.gorpipe.gornew.api.HeapRecordBatch;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.line.LineRecordBatch;

/**
 * Rows a batch keeps as whole lines, every column in place and tab-separated: line batches, and
 * heap batches read from text that nothing has rewritten. An operator that moves such rows can
 * move their bytes rather than their cells.
 */
final class LineRows {

    private LineRows() {}

    /** Whether the batch keeps its rows as lines. */
    static boolean has(RecordBatch b) {
        return b instanceof LineRecordBatch || b instanceof HeapRecordBatch h && h.hasLines();
    }

    /** The block the rows live in; only for a batch that {@link #has} lines. */
    static byte[] block(RecordBatch b) {
        return b instanceof LineRecordBatch l ? l.block() : ((HeapRecordBatch) b).lines();
    }

    static int rowStart(RecordBatch b, int r) {
        return b instanceof LineRecordBatch l ? l.rowStart(r) : ((HeapRecordBatch) b).rowStarts()[r];
    }

    /** Where cell {@code c} of row {@code r} ends; the next begins one tab later. */
    static int cellEnd(RecordBatch b, int c, int r) {
        return b instanceof LineRecordBatch l ? l.cellEnd(c, r) : ((HeapRecordBatch) b).cellEnd(c, r);
    }
}
