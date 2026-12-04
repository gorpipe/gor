package org.gorpipe.gornew.physical;

import org.gorpipe.gornew.api.*;

import java.util.*;

public final class VarJoinExec implements PhysicalPlan {
    /** Rows per output batch, as configured when this step was planned. */

    private final PhysicalPlan leftPlan;
    private final PhysicalPlan rightPlan;
    private final Schema outSchema;
    private final String emptyValue;

    public VarJoinExec(PhysicalPlan leftPlan, PhysicalPlan rightPlan,
                       Schema outSchema, String emptyValue) {
        this.leftPlan  = leftPlan;
        this.rightPlan = rightPlan;
        this.outSchema = outSchema;
        this.emptyValue = emptyValue;
    }

    @Override public Schema schema()                { return outSchema; }
    @Override public List<PhysicalPlan> children() { return List.of(leftPlan, rightPlan); }
    @Override public long rowsOut()                { return 0; }
    @Override public String toString()             { return "VarJoinExec"; }

    @Override
    public CloseableBatchIterator execute(ExecutionContext ctx) {
        return new VarJoinIt(leftPlan.execute(ctx), rightPlan.execute(ctx), ctx.rowModel(), ctx.defaultBatchSize());
    }

    private int rightDataCols() { return rightPlan.schema().size() - 2; }

    // Returns interval end for a right row: right.Pos + len(right.Alt), or right.Pos + 1 if no Alt col.
    private static int intervalEnd(RecordBatch b, int row) {
        int pos = b.column(1).getInt(row);
        if (b.schema().size() <= 3) return pos + 1;
        ColumnVector altCol = b.column(3);
        if (altCol.isNull(row)) return pos + 1;
        return pos + altCol.getString(row).length();
    }

    private final class VarJoinIt implements CloseableBatchIterator {
        /** Rows per output batch: the query's batch size. */
        private final int batchRows;
        private final CloseableBatchIterator leftIt;
        private final CloseableBatchIterator rightIt;
        private RecordBatch leftBatch;
        private int leftRow;
        private RecordBatch rightBatch;
        private int rightRow;
        private boolean rightConsumed = false;

        // Sliding window of right rows, copied out of their batches at buffer time. Holding
        // (batch, row) pairs instead would pin whole batches for as long as any one of their rows
        // is in the window, which under a model with off-heap buffers pins those buffers too.
        //
        // The rows live in a column buffer and the window is a list of indexes into it, so nothing
        // is turned into text on the way in or parsed back on the way out.
        private RowBuffer window = new RowBuffer(rightPlan.schema(), 1024);
        private int[] liveRow = new int[64];
        private int[] liveEnd = new int[64];
        private int liveCount;

        // Whether the left row under the cursor has had its matches found, and which window rows
        // they are. The cursor stays on the row, and its batch open, until they are all written:
        // copying the row out first cost a copy of every left row, matched or not.
        private boolean haveLeft;
        private int[] matches = new int[64];
        private int matchCount;
        private int matchIdx;

        private RecordBatch pending = null;
        private boolean exhausted = false;

        private final org.gorpipe.gornew.api.RowModel model;
        private final org.gorpipe.gornew.api.kernels.CopyKernel copy;
        private final DataType[] leftTypes = BatchCopy.typesOf(leftPlan.schema());

        VarJoinIt(CloseableBatchIterator leftIt, CloseableBatchIterator rightIt,
                  org.gorpipe.gornew.api.RowModel model, int batchRows) {
            this.batchRows = batchRows;
            this.leftIt = leftIt;
            this.rightIt = rightIt;
            this.model = model;
            this.copy = model.kernel(org.gorpipe.gornew.api.kernels.CopyKernel.class).orElse(null);
            // Prime the left and right cursors
            if (leftIt.hasNext()) { leftBatch = leftIt.next(); leftRow = 0; }
            if (rightIt.hasNext()) { rightBatch = rightIt.next(); rightRow = 0; }
        }

        private boolean hasLeft() { return leftBatch != null && leftRow < leftBatch.rowCount(); }
        private boolean hasRight() {
            if (rightConsumed) return false;
            if (rightBatch != null && rightRow < rightBatch.rowCount()) return true;
            // Try to load next batch
            if (rightBatch != null) rightBatch.close();
            if (rightIt.hasNext()) {
                rightBatch = rightIt.next();
                rightRow = 0;
                return rightRow < rightBatch.rowCount();
            }
            rightBatch = null;
            rightConsumed = true;
            return false;
        }

        private void advanceLeft() {
            if (leftBatch != null && leftRow + 1 < leftBatch.rowCount()) {
                leftRow++;
            } else {
                // Every row of the batch has had its matches written, so it is done with.
                if (leftBatch != null) leftBatch.close();
                if (leftIt.hasNext()) {
                    leftBatch = leftIt.next(); leftRow = 0;
                } else {
                    leftBatch = null;
                }
            }
        }

        private void advanceRight() {
            if (rightBatch != null && rightRow + 1 < rightBatch.rowCount()) {
                rightRow++;
            } else {
                // The window holds extracted rows, so the batch just finished is done.
                if (rightBatch != null) rightBatch.close();
                if (rightIt.hasNext()) {
                    rightBatch = rightIt.next(); rightRow = 0;
                } else {
                    rightBatch = null; rightConsumed = true;
                }
            }
        }

        @Override
        public boolean hasNext() { buildIfNeeded(); return pending != null; }

        @Override
        public RecordBatch next() {
            if (!hasNext()) throw new NoSuchElementException();
            RecordBatch b = pending; pending = null; return b;
        }

        @Override public void close() {
            if (leftBatch != null) { leftBatch.close(); leftBatch = null; }
            if (rightBatch != null) { rightBatch.close(); rightBatch = null; }
            leftIt.close();
            rightIt.close();
        }

        private void buildIfNeeded() {
            if (pending != null || exhausted) return;
            int lCols = leftPlan.schema().size();
            int rExtra = rightDataCols();

            // Rows are written straight into the query's model. Buffering them as text and letting
            // the model parse them back turned every number into a String and then back again.
            try (org.gorpipe.gornew.api.RowModel.BatchBuilder builder =
                         model.newBuilder(outSchema, batchRows)) {
                int n = 0;
                while (n < batchRows) {
                    // Emit pending matches for the current left row.
                    if (haveLeft) {
                        if (matchIdx < matchCount) {
                            for (int c = 0; c < lCols; c++) {
                                BatchCopy.copyCell(builder, c, n, leftBatch.column(c), leftRow,
                                        leftTypes[c], copy);
                            }
                            int wr = matches[matchIdx++];
                            for (int k = 0; k < rExtra; k++) {
                                window.writeCell(builder, k + 2, wr, lCols + k, n);
                            }
                            n++;
                            continue;
                        }
                        haveLeft = false;
                        advanceLeft();
                    }

                    if (!hasLeft()) { exhausted = true; break; }

                    String lChr = leftBatch.column(0).getString(leftRow);
                    int lPos = leftBatch.column(1).getInt(leftRow);

                    // Buffer right rows where right.chr <= left.chr AND right.pos <= left.pos.
                    while (hasRight()) {
                        String rChr = rightBatch.column(0).getString(rightRow);
                        int cmp = rChr.compareTo(lChr);
                        if (cmp > 0) break; // right chr past left chr
                        if (cmp < 0) {
                            // Right chr is behind the left stream, which only moves forward, so
                            // this row can never match. Skip it rather than buffer a chromosome.
                            advanceRight();
                            continue;
                        }
                        int rPos = rightBatch.column(1).getInt(rightRow);
                        if (rPos > lPos) break; // right pos past left pos
                        // An interval over before this left row is over before every later one
                        // too, the left stream only moving forward: it would be added only to be
                        // dropped, so it is not copied in at all.
                        int end = intervalEnd(rightBatch, rightRow);
                        if (end > lPos) addToWindow(end);
                        advanceRight();
                    }

                    expireWindow(lChr, lPos);
                    collectMatches(lChr, lPos);

                    haveLeft = true;
                    matchIdx = 0;
                }

                if (n == 0) { exhausted = true; return; }
                pending = builder.build(n);
            }
        }

        /** Copies the right row under the cursor into the window, with its interval end. */
        private void addToWindow(int end) {
            int row = window.addRow(rightBatch, rightRow);
            if (liveCount == liveRow.length) {
                liveRow = java.util.Arrays.copyOf(liveRow, liveCount * 2);
                liveEnd = java.util.Arrays.copyOf(liveEnd, liveCount * 2);
            }
            liveRow[liveCount] = row;
            liveEnd[liveCount] = end;
            liveCount++;
        }

        /** Drops window entries whose interval has ended, compacting the index list. */
        private void expireWindow(String lChr, int lPos) {
            int write = 0;
            for (int i = 0; i < liveCount; i++) {
                int row = liveRow[i];
                String rChr = window.getString(0, row);
                // Keep if the chromosome is not yet reached, or the interval still covers ahead.
                if (rChr.compareTo(lChr) > 0 || (rChr.equals(lChr) && liveEnd[i] > lPos)) {
                    liveRow[write] = row;
                    liveEnd[write] = liveEnd[i];
                    write++;
                }
            }
            liveCount = write;
            compactWindowIfSparse();
        }

        /**
         * Rebuilds the window buffer when most of its rows have expired.
         *
         * Expiring only drops indexes, so without this the buffer would grow for the length of the
         * stream even though the window itself stays small.
         */
        private void compactWindowIfSparse() {
            if (window.size() < 4096 || window.size() < liveCount * 4L) return;
            RowBuffer compacted = new RowBuffer(rightPlan.schema(), Math.max(1024, liveCount * 2));
            for (int i = 0; i < liveCount; i++) {
                liveRow[i] = compacted.copyRowFrom(window, liveRow[i]);
            }
            window = compacted;
        }

        private void collectMatches(String lChr, int lPos) {
            matchCount = 0;
            for (int i = 0; i < liveCount; i++) {
                int row = liveRow[i];
                if (!window.getString(0, row).equals(lChr)) continue;
                if (window.getInt(1, row) <= lPos && liveEnd[i] > lPos) {
                    if (matchCount == matches.length) {
                        matches = java.util.Arrays.copyOf(matches, matchCount * 2);
                    }
                    matches[matchCount++] = row;
                }
            }
        }

    }
}
