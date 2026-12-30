package org.gorpipe.gornew.physical.expr;

import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.kernels.FilterKernel;
import org.gorpipe.gornew.physical.PhysicalExpr;
import org.gorpipe.gornew.physical.SelectionVectorBatch;

/**
 * An expression worked out only for some rows of a batch, as old gorpipe works out an IF's
 * branch or the right side of AND and OR only for the rows that need it.
 *
 * {@link #at} says where in {@link #values} a row of the batch is; a row not worked out is
 * never asked for.
 */
record OnRows(ColumnVector values, int[] at) {

    /** Row {@code i} of the batch, in {@link #values}. */
    int row(int i) {
        return at == null ? i : at[i];
    }

    /** Works {@code e} out for the rows where {@code wanted[i]} is {@code want}. */
    static OnRows of(PhysicalExpr e, RecordBatch batch, FilterKernel filter, boolean[] wanted, boolean want) {
        int n = batch.rowCount();
        int[] keep = new int[n];
        int k = 0;
        for (int i = 0; i < n; i++) {
            if (wanted[i] == want) keep[k++] = i;
        }
        if (k == n) return new OnRows(e.evaluate(batch, filter), null);
        int[] at = new int[n];
        java.util.Arrays.fill(at, -1);
        if (k == 0) return new OnRows(null, at);
        for (int j = 0; j < k; j++) at[keep[j]] = j;
        // A view of the rows, not closed here: closing it closes the batch, which is not ours.
        RecordBatch rows = SelectionVectorBatch.of(batch, keep, k);
        return new OnRows(e.evaluate(rows, filter), at);
    }
}
