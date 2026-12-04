package org.gorpipe.gornew.physical;

import org.gorpipe.gornew.api.*;

import java.util.*;

public final class AtExtremaExec implements PhysicalPlan {
    /** Rows per output batch, as configured when this step was planned. */

    private final PhysicalPlan child;
    private final int binSize;
    private final int targetCol;
    private final boolean isMax;
    private final Schema outSchema;

    public AtExtremaExec(PhysicalPlan child, int binSize, int targetCol,
                         boolean isMax, Schema outSchema) {
        this.child     = child;
        this.binSize   = binSize;
        this.targetCol = targetCol;
        this.isMax     = isMax;
        this.outSchema = outSchema;
    }

    @Override public Schema schema()                { return outSchema; }
    @Override public List<PhysicalPlan> children() { return List.of(child); }
    @Override public long rowsOut()                { return 0; }
    @Override public String toString()             { return (isMax ? "AtMaxExec" : "AtMinExec"); }

    @Override
    public CloseableBatchIterator execute(ExecutionContext ctx) {
        return new AtIt(child.execute(ctx), ctx.rowModel(), ctx.defaultBatchSize());
    }

    private final class AtIt implements CloseableBatchIterator {
        /** Rows per output batch: the query's batch size. */
        private final int batchRows;
        private final CloseableBatchIterator src;
        private final org.gorpipe.gornew.api.RowModel model;
        private final DataType[] types = BatchCopy.typesOf(outSchema);
        private final org.gorpipe.gornew.api.kernels.CopyKernel copy;
        // The current bin's extreme row, held where it lies: its batch stays open until the row
        // is written. Copying it out each time a better one came along, then again into a queue
        // and again into the output, was three copies of nearly every row.
        private RecordBatch winBatch;
        private int winRow;
        private String windowChr = null;
        private int windowBin   = -1;
        private double extremeNum;
        // Extreme rows of closed bins, noted for the output batch being built and copied into it
        // a column at a time: their rows in pickBatch, from output row pickFrom on.
        private RecordBatch pickBatch;
        private int[] picks;
        private int pickCount;
        private int pickFrom;
        private RecordBatch pending = null;
        private boolean exhausted = false;

        private RecordBatch curBatch = null;
        private int curRow = 0;

        AtIt(CloseableBatchIterator src, org.gorpipe.gornew.api.RowModel model, int batchRows) {
            this.batchRows = batchRows;
            this.src = src;
            this.model = model;
            this.copy = model.kernel(org.gorpipe.gornew.api.kernels.CopyKernel.class).orElse(null);
            this.picks = new int[batchRows];
            loadNextBatch();
        }

        private void loadNextBatch() {
            RecordBatch done = curBatch;
            curBatch = src.hasNext() ? src.next() : null;
            curRow = 0;
            release(done);
        }

        /**
         * Closes a batch nothing holds any more. Called with a batch each time one of the three
         * that can hold it — the cursor, the bin's extreme row, the noted picks — moves off it,
         * so it is closed by the last of them to go.
         */
        private void release(RecordBatch b) {
            if (b != null && b != curBatch && b != winBatch && b != pickBatch) b.close();
        }

        private void advance() {
            curRow++;
            if (curBatch != null && curRow >= curBatch.rowCount()) loadNextBatch();
        }

        private boolean hasRow() { return curBatch != null && curRow < curBatch.rowCount(); }

        @Override
        public boolean hasNext() { buildIfNeeded(); return pending != null; }

        @Override
        public RecordBatch next() {
            if (!hasNext()) throw new NoSuchElementException();
            RecordBatch b = pending; pending = null; return b;
        }

        @Override public void close() {
            RecordBatch[] held = {curBatch, winBatch, pickBatch};
            curBatch = winBatch = pickBatch = null;
            for (int i = 0; i < held.length; i++) {
                boolean seen = false;
                for (int j = 0; j < i; j++) seen |= held[j] == held[i];
                if (held[i] != null && !seen) held[i].close();
            }
            src.close();
        }

        private void buildIfNeeded() {
            if (pending != null || exhausted) return;

            try (org.gorpipe.gornew.api.RowModel.BatchBuilder builder =
                         model.newBuilder(outSchema, batchRows)) {
                int n = 0;
                while (n < batchRows) {
                    if (!hasRow()) {
                        if (winBatch != null) emitWindow(builder, n++);
                        exhausted = true;
                        break;
                    }

                    String chr = curBatch.column(0).getString(curRow);
                    int pos = curBatch.column(1).getInt(curRow);
                    // Positions count from 1: a bin of size n holds positions s+1 to s+n.
                    int bin = binSize > 0 ? (pos - 1) / binSize : 0;

                    if (winBatch != null && (!chr.equals(windowChr) || bin != windowBin)) {
                        // The row under the cursor starts the next bin once there is room.
                        emitWindow(builder, n++);
                        continue;
                    }

                    double value = valueAt();
                    if (winBatch == null) {
                        // The bin's first row holds until a later one is strictly better.
                        windowChr = chr;
                        windowBin = bin;
                        extremeNum = value;
                        holdWindow();
                    } else if (isMax ? value > extremeNum : value < extremeNum) {
                        // An empty cell is NaN, which is never better and which nothing beats:
                        // a bin whose first row is empty keeps that row, as in old gorpipe.
                        extremeNum = value;
                        holdWindow();
                    }
                    advance();
                }

                flushPicks(builder);
                RecordBatch done = pickBatch;
                pickBatch = null;
                release(done);
                if (n == 0) { exhausted = true; return; }
                pending = builder.build(n);
            }
        }

        /** Makes the row under the cursor the bin's extreme. */
        private void holdWindow() {
            RecordBatch before = winBatch;
            winBatch = curBatch;
            winRow = curRow;
            if (before != winBatch) release(before);
        }

        /** Notes the bin's extreme row for output row {@code n} and closes the bin. */
        private void emitWindow(org.gorpipe.gornew.api.RowModel.BatchBuilder builder, int n) {
            if (pickBatch != winBatch) {
                flushPicks(builder);
                RecordBatch before = pickBatch;
                pickBatch = winBatch;
                release(before);
            }
            if (pickCount == 0) pickFrom = n;
            picks[pickCount++] = winRow;
            RecordBatch held = winBatch;
            winBatch = null;
            windowChr = null;
            windowBin = -1;
            release(held);
        }

        /** Copies the noted rows into their output rows, a column at a time. */
        private void flushPicks(org.gorpipe.gornew.api.RowModel.BatchBuilder builder) {
            if (pickCount == 0) return;
            // The same batch is passed as the second so that a model copying a stretch whole,
            // which wants both sides, takes it.
            BatchCopy.copyPicked(builder, types, pickBatch, pickBatch, picks, pickCount, pickFrom,
                    false, copy);
            pickCount = 0;
        }

        /**
         * The target value of the row under the cursor, as old gorpipe's ATMAX and ATMIN read it:
         * a number, NaN for an empty cell, and an error for text that is not a number — old
         * gorpipe compares text only when told to with -s, which runs on old gorpipe.
         */
        private double valueAt() {
            ColumnVector v = curBatch.column(targetCol);
            if (v.isNull(curRow)) return Double.NaN;
            DataType type = curBatch.schema().field(targetCol).type();
            if (type == DataType.INT || type == DataType.LONG || type == DataType.DOUBLE) {
                return v.getDouble(curRow);
            }
            String text = v.getString(curRow).trim();
            if (text.isEmpty()) return Double.NaN;
            try {
                return Double.parseDouble(text);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException((isMax ? "ATMAX" : "ATMIN") + ": '" + text
                        + "' in column " + curBatch.schema().field(targetCol).name()
                        + " is not a number; use -s to compare as text");
            }
        }

    }
}
