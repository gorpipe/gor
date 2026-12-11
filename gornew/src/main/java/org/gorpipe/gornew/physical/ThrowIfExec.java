package org.gorpipe.gornew.physical;

import org.gorpipe.exceptions.GorDataException;
import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.ExecutionContext;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.api.kernels.FilterKernel;
import org.gorpipe.gornew.api.kernels.Kernels;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * THROWIF: passes each batch on as it is, until a row meets the condition. The rows before that
 * one are passed on, as old gorpipe passes them on a row at a time, and the step fails if more is
 * asked of it — with old gorpipe's {@link GorDataException}, carrying the header and the row.
 */
public final class ThrowIfExec implements PhysicalPlan {
    private final PhysicalPlan input;
    private final PhysicalExpr predicate;
    private final String message;
    private final boolean retriable;
    private final AtomicLong rowsOut = new AtomicLong();

    public ThrowIfExec(PhysicalPlan input, PhysicalExpr predicate, String message, boolean retriable) {
        this.input = input;
        this.predicate = predicate;
        this.message = message;
        this.retriable = retriable;
    }

    @Override
    public Schema schema() {
        return input.schema();
    }

    @Override
    public CloseableBatchIterator execute(ExecutionContext ctx) {
        CloseableBatchIterator inner = input.execute(ctx);
        FilterKernel filter = ctx.rowModel().kernel(FilterKernel.class).orElseGet(Kernels::genericFilter);
        return new CloseableBatchIterator() {
            RecordBatch next;
            RuntimeException pending;

            @Override
            public boolean hasNext() {
                if (next != null) return true;
                if (pending != null) {
                    RuntimeException p = pending;
                    pending = null;
                    throw p;
                }
                if (!inner.hasNext()) return false;
                RecordBatch b = inner.next();
                RecordBatch passed = b;
                RuntimeException failure = null;
                int hit;
                try {
                    hit = firstHit(b, filter);
                } catch (RuntimeException failed) {
                    // A row the condition cannot be worked out for: the rows before it are
                    // checked and passed on, and the failure is raised after them.
                    RowsBeforeFailure split = RowsBeforeFailure.of(predicate, b, filter, failed);
                    if (split.before() == null) {
                        b.close();
                        throw split.failure();
                    }
                    passed = split.before();
                    failure = split.failure();
                    try {
                        hit = firstHit(passed, filter);
                    } catch (RuntimeException again) {
                        passed.close();
                        throw again;
                    }
                }
                if (hit >= 0) {
                    failure = thrown(passed, hit);
                    if (hit == 0) {
                        passed.close();
                        throw failure;
                    }
                    int[] rows = new int[hit];
                    for (int r = 0; r < hit; r++) rows[r] = r;
                    passed = SelectionVectorBatch.of(passed, rows, hit);
                }
                next = passed;
                pending = failure;
                return true;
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
                if (next != null) {
                    next.close();
                    next = null;
                }
                inner.close();
            }
        };
    }

    /** The first row of the batch that meets the condition, or -1. */
    private int firstHit(RecordBatch batch, FilterKernel filter) {
        ColumnVector v = predicate.evaluate(batch, filter);
        int n = batch.rowCount();
        for (int i = 0; i < n; i++) {
            if (!v.isNull(i) && v.getBoolean(i)) return i;
        }
        return -1;
    }

    /** Old gorpipe's failure for row {@code row}: its message, the header and the row as text. */
    private GorDataException thrown(RecordBatch batch, int row) {
        Schema s = batch.schema();
        StringBuilder header = new StringBuilder();
        StringBuilder line = new StringBuilder();
        for (int c = 0; c < s.size(); c++) {
            if (c > 0) {
                header.append('\t');
                line.append('\t');
            }
            header.append(s.field(c).name());
            ColumnVector col = batch.column(c);
            if (!col.isNull(row)) line.append(col.getString(row));
        }
        GorDataException ex = new GorDataException(message, -1, header.toString(), line.toString(), null, false);
        if (retriable) ex.fullRetry();
        return ex;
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
        return "ThrowIfExec";
    }
}
