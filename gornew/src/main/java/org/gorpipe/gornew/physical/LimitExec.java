package org.gorpipe.gornew.physical;

import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.ExecutionContext;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.RowModel;
import org.gorpipe.gornew.api.Schema;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

public final class LimitExec implements PhysicalPlan {
    private final PhysicalPlan input;
    private final long n;
    private final AtomicLong rowsOut = new AtomicLong();

    public LimitExec(PhysicalPlan input, long n) {
        this.input = input;
        this.n = n;
    }

    @Override
    public Schema schema() {
        return input.schema();
    }

    @Override
    public CloseableBatchIterator execute(ExecutionContext ctx) {
        CloseableBatchIterator inner = input.execute(ctx);
        RowModel model = ctx.rowModel();
        return new CloseableBatchIterator() {
            long remaining = n;

            @Override
            public boolean hasNext() {
                return remaining > 0 && inner.hasNext();
            }

            @Override
            public RecordBatch next() {
                RecordBatch b = inner.next();
                RecordBatch out;
                if (b.rowCount() <= remaining) {
                    remaining -= b.rowCount();
                    out = b;
                } else {
                    out = truncate(b, (int) remaining, model);
                    remaining = 0;
                }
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
     * Shortens a batch without copying anything: the same vectors, a smaller row count.
     *
     * Consumers iterate {@code rowCount()} and never read {@code ColumnVector.size()}, so the
     * extra values past the limit are simply never visited. Ownership of the input passes to the
     * returned batch.
     */
    private static RecordBatch truncate(RecordBatch batch, int keep, RowModel model) {
        return model.derive(batch.schema(), batch.columns(), keep, batch);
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
        return "LimitExec(" + n + ")";
    }
}
