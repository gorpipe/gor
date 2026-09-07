package org.gorpipe.gornew.physical;

import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.ExecutionContext;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.RowModel;
import org.gorpipe.gornew.api.Schema;

import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.concurrent.atomic.AtomicLong;

public final class MergeExec implements PhysicalPlan {
    private static final int OUT_BATCH_SIZE = 1024;

    private final PhysicalPlan leftPlan;
    private final PhysicalPlan rightPlan;
    private final Schema outSchema;
    private final boolean ordered;
    private final AtomicLong rowsOut = new AtomicLong();

    public MergeExec(PhysicalPlan leftPlan, PhysicalPlan rightPlan, Schema outSchema) {
        this.leftPlan = leftPlan;
        this.rightPlan = rightPlan;
        this.outSchema = outSchema;
        this.ordered = outSchema.genomicOrdered();
    }

    @Override
    public Schema schema() {
        return outSchema;
    }

    @Override
    public CloseableBatchIterator execute(ExecutionContext ctx) {
        CloseableBatchIterator left = leftPlan.execute(ctx);
        CloseableBatchIterator right = rightPlan.execute(ctx);
        return ordered ? new OrderedMergeIt(left, right, ctx.rowModel()) : new ConcatIt(left, right);
    }

    @Override
    public List<PhysicalPlan> children() {
        return List.of(leftPlan, rightPlan);
    }

    @Override
    public long rowsOut() {
        return rowsOut.get();
    }

    @Override
    public String toString() {
        return "MergeExec(" + (ordered ? "k-way-merge" : "concat") + ")";
    }

    private final class ConcatIt implements CloseableBatchIterator {
        private CloseableBatchIterator current;
        private final CloseableBatchIterator next;
        private boolean switched = false;

        ConcatIt(CloseableBatchIterator first, CloseableBatchIterator second) {
            this.current = first;
            this.next = second;
        }

        @Override
        public boolean hasNext() {
            while (!current.hasNext()) {
                if (switched) return false;
                current.close();
                current = next;
                switched = true;
            }
            return true;
        }

        @Override
        public RecordBatch next() {
            if (!hasNext()) throw new NoSuchElementException();
            RecordBatch b = current.next();
            rowsOut.addAndGet(b.rowCount());
            return b;
        }

        @Override
        public void close() {
            current.close();
            if (!switched) next.close();
        }
    }

    private final class OrderedMergeIt implements CloseableBatchIterator {
        private final Cursor leftCur;
        private final Cursor rightCur;
        private RecordBatch pending;
        private boolean closed = false;

        private final RowModel model;

        OrderedMergeIt(CloseableBatchIterator left, CloseableBatchIterator right, RowModel model) {
            this.model = model;
            this.leftCur = new Cursor(left);
            this.rightCur = new Cursor(right);
        }

        @Override
        public boolean hasNext() {
            ensureBuilt();
            return pending != null;
        }

        @Override
        public RecordBatch next() {
            ensureBuilt();
            if (pending == null) throw new NoSuchElementException();
            RecordBatch b = pending;
            pending = null;
            rowsOut.addAndGet(b.rowCount());
            return b;
        }

        private void ensureBuilt() {
            if (pending != null || closed) return;
            if (!leftCur.hasRow() && !rightCur.hasRow()) return;

            // Rows go straight into the query's model; assembling heap arrays first would cost a
            // second full copy of the batch under a model that is not heap-backed.
            try (RowModel.BatchBuilder builder = model.newBuilder(outSchema, OUT_BATCH_SIZE)) {
                int n = 0;
                while (n < OUT_BATCH_SIZE && (leftCur.hasRow() || rightCur.hasRow())) {
                    Cursor chosen;
                    if (!leftCur.hasRow()) chosen = rightCur;
                    else if (!rightCur.hasRow()) chosen = leftCur;
                    else {
                        int cmp = compareByKey(leftCur, rightCur);
                        chosen = cmp <= 0 ? leftCur : rightCur;
                    }
                    BatchCopy.copyRow(builder, outSchema, chosen.batch, chosen.row, n);
                    chosen.advance();
                    n++;
                }
                if (n == 0) return;
                pending = builder.build(n);
            }
        }

        private int compareByKey(Cursor a, Cursor b) {
            // Compared in place: chromosome ordering runs on every row of both inputs.
            int cmp = a.batch.column(0).compareString(a.row, b.batch.column(0), b.row);
            if (cmp != 0) return cmp;
            return Integer.compare(a.batch.column(1).getInt(a.row), b.batch.column(1).getInt(b.row));
        }

        @Override
        public void close() {
            closed = true;
            leftCur.close();
            rightCur.close();
        }
    }

    private static final class Cursor {
        final CloseableBatchIterator it;
        RecordBatch batch;
        int row;

        Cursor(CloseableBatchIterator it) {
            this.it = it;
            advance();
        }

        boolean hasRow() {
            return batch != null && row < batch.rowCount();
        }

        void advance() {
            if (batch != null) row++;
            while (batch == null || row >= batch.rowCount()) {
                release();
                if (!it.hasNext()) return;
                batch = it.next();
                row = 0;
            }
        }

        private void release() {
            if (batch != null) {
                batch.close();
                batch = null;
            }
        }

        void close() {
            release();
            it.close();
        }
    }
}
