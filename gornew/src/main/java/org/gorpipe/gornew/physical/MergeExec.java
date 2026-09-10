package org.gorpipe.gornew.physical;

import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.ExecutionContext;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.RowModel;
import org.gorpipe.gornew.api.kernels.Kernels;
import org.gorpipe.gornew.api.kernels.PositionKernel;
import org.gorpipe.gornew.api.kernels.RunKernel;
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
            // Resolved once and shared by both sides: the model does not change mid-query.
            PositionKernel positions = model.kernel(PositionKernel.class)
                    .orElseGet(Kernels::genericPositions);
            RunKernel runs = model.kernel(RunKernel.class).orElseGet(Kernels::genericRun);
            this.leftCur = new Cursor(left, positions, runs);
            this.rightCur = new Cursor(right, positions, runs);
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
            // Both keys come from what the cursors already read, so a comparison touches no column.
            int cmp = a.chromosome().compareTo(b.chromosome());
            if (cmp != 0) return cmp;
            return java.lang.Long.compare(a.position(), b.position());
        }

        @Override
        public void close() {
            closed = true;
            leftCur.close();
            rightCur.close();
        }
    }

    /**
     * One side of the merge, with its batch's keys read up front.
     *
     * The comparison runs on every row of both inputs and re-reads whichever side did not move, so
     * reading a position per comparison means reading the same cell several times — and re-parsing
     * it, on a column that still holds its text. Positions are read once per batch through the
     * model's kernel, and the chromosome once per run of equal values, which is what a sorted
     * column mostly is.
     */
    private static final class Cursor {
        final CloseableBatchIterator it;
        private final PositionKernel positions;
        private final RunKernel runs;
        RecordBatch batch;
        int row;
        /** Positions of the current batch, filled when it is loaded. */
        private long[] pos = new long[0];
        /** The current chromosome and the row its run ends at. */
        private String chrom;
        private int chromRunEnd;

        Cursor(CloseableBatchIterator it, PositionKernel positions, RunKernel runs) {
            this.it = it;
            this.positions = positions;
            this.runs = runs;
            advance();
        }

        boolean hasRow() {
            return batch != null && row < batch.rowCount();
        }

        /** The current row's position, from the array rather than the column. */
        long position() {
            return pos[row];
        }

        /** The current row's chromosome, read once per run of equal values. */
        String chromosome() {
            if (row >= chromRunEnd) {
                ColumnVector chrCol = batch.column(0);
                chromRunEnd = runs.runEnd(chrCol, row, batch.rowCount());
                chrom = chrCol.getString(row);
            }
            return chrom;
        }

        void advance() {
            if (batch != null) row++;
            while (batch == null || row >= batch.rowCount()) {
                release();
                if (!it.hasNext()) return;
                batch = it.next();
                row = 0;
                loadKeys();
            }
        }

        private void loadKeys() {
            int rows = batch.rowCount();
            if (pos.length < rows) pos = new long[rows];
            positions.positions(batch.column(1), 0, rows, pos);
            chromRunEnd = 0;
            chrom = null;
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
