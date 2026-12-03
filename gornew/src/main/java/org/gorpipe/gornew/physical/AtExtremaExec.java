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
        // The current bin's extreme row, and the rows ready to emit. Both are
        // column buffers: holding them as text rendered every value and parsed it back when the
        // output batch was built.
        private final RowBuffer windowBuf;
        private final RowBuffer outQueue;
        private int outQueueRead;
        private String windowChr = null;
        private int windowBin   = -1;
        private double extremeNum;
        private RecordBatch pending = null;
        private boolean exhausted = false;

        private RecordBatch curBatch = null;
        private int curRow = 0;

        AtIt(CloseableBatchIterator src, org.gorpipe.gornew.api.RowModel model, int batchRows) {
            this.batchRows = batchRows;
            this.src = src;
            this.model = model;
            this.windowBuf = new RowBuffer(outSchema, 64);
            this.outQueue = new RowBuffer(outSchema, batchRows);
            loadNextBatch();
        }

        private void loadNextBatch() {
            // Rows are copied into String[] as they are read, so the batch just finished is done.
            if (curBatch != null) curBatch.close();
            curBatch = src.hasNext() ? src.next() : null;
            curRow = 0;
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
            if (curBatch != null) {
                curBatch.close();
                curBatch = null;
            }
            src.close();
        }

        private void buildIfNeeded() {
            if (pending != null || exhausted) return;

            // Rows are written straight into the query's model rather than buffered as text.
            try (org.gorpipe.gornew.api.RowModel.BatchBuilder builder =
                         model.newBuilder(outSchema, batchRows)) {
                int n = 0;
                while (n < batchRows) {
                    n = drainQueue(builder, n);
                    if (n >= batchRows) break;

                    if (!hasRow()) {
                        flushWindow();
                        n = drainQueue(builder, n);
                        exhausted = true;
                        break;
                    }

                    String chr = curBatch.column(0).getString(curRow);
                    int pos = curBatch.column(1).getInt(curRow);
                    // Positions count from 1: a bin of size n holds positions s+1 to s+n.
                    int bin = binSize > 0 ? (pos - 1) / binSize : 0;

                    if (windowChr != null && (!chr.equals(windowChr) || bin != windowBin)) {
                        flushWindow();
                    }

                    double value = valueAt();
                    if (windowChr == null) {
                        // The bin's first row holds until a later one is strictly better.
                        windowChr = chr;
                        windowBin = bin;
                        extremeNum = value;
                        windowBuf.clear();
                        windowBuf.addRow(curBatch, curRow);
                    } else if (isMax ? value > extremeNum : value < extremeNum) {
                        // An empty cell is NaN, which is never better and which nothing beats:
                        // a bin whose first row is empty keeps that row, as in old gorpipe.
                        extremeNum = value;
                        windowBuf.clear();
                        windowBuf.addRow(curBatch, curRow);
                    }
                    advance();
                }

                if (n == 0) { exhausted = true; return; }
                pending = builder.build(n);
            }
        }

        /** Writes as many queued rows as will fit, returning the new row count. */
        private int drainQueue(org.gorpipe.gornew.api.RowModel.BatchBuilder builder, int n) {
            while (outQueueRead < outQueue.size() && n < batchRows) {
                outQueue.writeRow(builder, outQueueRead++, n);
                n++;
            }
            if (outQueueRead == outQueue.size() && outQueue.size() > 0) {
                outQueue.clear();
                outQueueRead = 0;
            }
            return n;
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

        private void flushWindow() {
            for (int r = 0; r < windowBuf.size(); r++) {
                outQueue.copyRowFrom(windowBuf, r);
            }
            windowBuf.clear();
            windowChr = null;
            windowBin = -1;
        }

    }
}
