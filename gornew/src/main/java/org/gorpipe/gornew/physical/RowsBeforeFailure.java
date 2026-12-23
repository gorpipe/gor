package org.gorpipe.gornew.physical;

import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.kernels.FilterKernel;

/**
 * The rows of a batch before the first an expression fails on.
 *
 * Old gorpipe works a CALC or WHERE out a row at a time, so it passes on every row before the one
 * it fails on, and a step after it that has what it needs — a TOP — stops it before it gets
 * there: {@code calc x float(Txt) | top 1} answers if the first row's Txt is a number. gornew works
 * a batch out at once; when that fails, the step finds the row, passes on the rows before it, and
 * fails only if more is asked of it.
 */
record RowsBeforeFailure(RecordBatch before, RuntimeException failure) {

    /**
     * Finds the first row of {@code batch} the expression fails on, working rows out one at a
     * time; called only once the batch as a whole has failed with {@code failed}. {@link #before}
     * is a view of the rows before it, which owns the batch, or null when it is the first row —
     * or when no row fails alone, and the failure is the batch's.
     */
    static RowsBeforeFailure of(PhysicalExpr expr, RecordBatch batch, FilterKernel filter, RuntimeException failed) {
        int n = batch.rowCount();
        for (int i = 0; i < n; i++) {
            try {
                // A view of the row, not closed: closing it closes the batch.
                expr.evaluate(SelectionVectorBatch.of(batch, new int[] {i}, 1), filter);
            } catch (RuntimeException rowFailed) {
                if (i == 0) return new RowsBeforeFailure(null, rowFailed);
                int[] rows = new int[i];
                for (int r = 0; r < i; r++) rows[r] = r;
                return new RowsBeforeFailure(SelectionVectorBatch.of(batch, rows, i), rowFailed);
            }
        }
        return new RowsBeforeFailure(null, failed);
    }
}
