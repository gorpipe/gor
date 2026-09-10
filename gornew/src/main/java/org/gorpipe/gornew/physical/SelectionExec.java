package org.gorpipe.gornew.physical;

import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.ExecutionContext;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.RowModel;
import org.gorpipe.gornew.api.kernels.FilterKernel;
import org.gorpipe.gornew.api.kernels.Kernels;
import org.gorpipe.gornew.api.Schema;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

public final class SelectionExec implements PhysicalPlan {
    private final PhysicalPlan input;
    private final PhysicalExpr predicate;
    private final AtomicLong rowsOut = new AtomicLong();

    public SelectionExec(PhysicalPlan input, PhysicalExpr predicate) {
        this.input = input;
        this.predicate = predicate;
    }

    @Override
    public Schema schema() {
        return input.schema();
    }

    @Override
    public CloseableBatchIterator execute(ExecutionContext ctx) {
        CloseableBatchIterator inner = input.execute(ctx);
        RowModel model = ctx.rowModel();
        // Resolved once: the predicate is evaluated per batch, the model does not change.
        FilterKernel filter = model.kernel(FilterKernel.class).orElseGet(Kernels::genericFilter);
        return new CloseableBatchIterator() {
            RecordBatch next;

            @Override
            public boolean hasNext() {
                while (next == null && inner.hasNext()) {
                    RecordBatch b = inner.next();
                    RecordBatch filtered = filter(b, filter);
                    if (filtered.rowCount() > 0) {
                        next = filtered;
                    } else {
                        // Nothing survived the predicate. The batch still has to be released —
                        // it is a fresh allocation whenever any row was dropped.
                        filtered.close();
                    }
                }
                return next != null;
            }

            @Override
            public RecordBatch next() {
                if (!hasNext()) throw new java.util.NoSuchElementException();
                RecordBatch out = next;
                next = null;
                rowsOut.addAndGet(out.rowCount());
                return out;
            }

            @Override
            public void close() {
                inner.close();
            }
        };
    }

    /**
     * The surviving rows of {@code batch}, as a view onto it.
     *
     * Gathering them into a new batch copies every column of every surviving row, which on wide
     * input is most of what the operator does — and all it changed was which rows are wanted. The
     * predicate result becomes an array of row indexes instead, and the batch that comes out reads
     * through it.
     */
    private RecordBatch filter(RecordBatch batch, FilterKernel kernel) {
        ColumnVector predVec = predicate.evaluate(batch, kernel);
        int n = batch.rowCount();
        int[] keep = new int[n];
        int kept = 0;
        for (int i = 0; i < n; i++) {
            if (!predVec.isNull(i) && predVec.getBoolean(i)) {
                keep[kept++] = i;
            }
        }
        // Every row survived: hand the input straight through, ownership included.
        if (kept == n) return batch;
        return SelectionVectorBatch.of(batch, keep, kept);
    }

    @Override
    public List<PhysicalPlan> children() {
        return List.of(input);
    }

    @Override
    public long rowsOut() {
        return rowsOut.get();
    }

    @Override
    public String toString() {
        return "SelectionExec";
    }
}
