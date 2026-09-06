package org.gorpipe.gornew.physical;

import org.gorpipe.gornew.api.*;

import java.util.*;

public final class VarJoinExec implements PhysicalPlan {
    private static final int OUT_BATCH_SIZE = 1024;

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
        return new VarJoinIt(leftPlan.execute(ctx), rightPlan.execute(ctx), ctx.rowModel());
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

    /** A right row lifted out of its batch: the join key, its interval end, and its data columns. */
    private record RightRow(String chr, int pos, int end, String[] data) {}

    private final class VarJoinIt implements CloseableBatchIterator {
        private final CloseableBatchIterator leftIt;
        private final CloseableBatchIterator rightIt;
        private RecordBatch leftBatch;
        private int leftRow;
        private RecordBatch rightBatch;
        private int rightRow;
        private boolean rightConsumed = false;

        // Sliding window of right rows, extracted at buffer time. Holding (batch, row) pairs
        // instead would pin whole batches for as long as any one of their rows is in the window,
        // which under a model with off-heap buffers means holding those buffers too.
        private final List<RightRow> window = new ArrayList<>();

        // For current left row: extracted data + matching right data
        private String[] currentLeft = null;
        private final List<String[]> matches = new ArrayList<>();
        private int matchIdx = 0;

        private RecordBatch pending = null;
        private boolean exhausted = false;

        private final org.gorpipe.gornew.api.RowModel model;

        VarJoinIt(CloseableBatchIterator leftIt, CloseableBatchIterator rightIt,
                  org.gorpipe.gornew.api.RowModel model) {
            this.leftIt = leftIt;
            this.rightIt = rightIt;
            this.model = model;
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

        /** Copies the right row under the cursor out of its batch. */
        private RightRow extractRight(int rExtra) {
            String chr = rightBatch.column(0).getString(rightRow);
            int pos = rightBatch.column(1).getInt(rightRow);
            int end = intervalEnd(rightBatch, rightRow);
            String[] data = new String[rExtra];
            for (int c = 0; c < rExtra; c++) {
                ColumnVector v = rightBatch.column(c + 2);
                data[c] = v.isNull(rightRow) ? "" : v.getString(rightRow);
            }
            return new RightRow(chr, pos, end, data);
        }

        private void advanceLeft() {
            if (leftBatch != null && leftRow + 1 < leftBatch.rowCount()) {
                leftRow++;
            } else {
                // currentLeft holds a copy of the row, so the batch just finished is done.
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
            String[][] outRows = new String[OUT_BATCH_SIZE][lCols + rExtra];
            int n = 0;

            while (n < OUT_BATCH_SIZE) {
                // Emit pending matches for current left row
                if (currentLeft != null && matchIdx < matches.size()) {
                    System.arraycopy(currentLeft, 0, outRows[n], 0, lCols);
                    System.arraycopy(matches.get(matchIdx), 0, outRows[n], lCols, rExtra);
                    matchIdx++;
                    n++;
                    continue;
                }
                currentLeft = null;

                if (!hasLeft()) { exhausted = true; break; }

                String lChr = leftBatch.column(0).getString(leftRow);
                int lPos = leftBatch.column(1).getInt(leftRow);

                // Advance right: buffer right rows where right.chr <= left.chr AND right.pos <= left.pos
                while (hasRight()) {
                    String rChr = rightBatch.column(0).getString(rightRow);
                    int cmp = rChr.compareTo(lChr);
                    if (cmp > 0) break; // right chr past left chr
                    if (cmp < 0) {
                        // Right chr is behind the left stream, which only moves forward, so this
                        // row can never match. Skip it instead of buffering the whole chromosome.
                        advanceRight();
                        continue;
                    }
                    int rPos = rightBatch.column(1).getInt(rightRow);
                    if (rPos > lPos) break; // right pos past left pos
                    window.add(extractRight(rExtra));
                    advanceRight();
                }

                // Expire window entries whose interval has ended.
                int writeIdx = 0;
                for (int i = 0; i < window.size(); i++) {
                    RightRow rr = window.get(i);
                    // Keep if: different chr (not yet reached) OR interval still covers future positions
                    if (rr.chr.compareTo(lChr) > 0 || (rr.chr.equals(lChr) && rr.end > lPos)) {
                        if (writeIdx != i) window.set(writeIdx, rr);
                        writeIdx++;
                    }
                }
                while (window.size() > writeIdx) window.remove(window.size() - 1);

                // Collect matching right rows: right.chr == left.chr AND rPos <= lPos AND rEnd > lPos
                matches.clear();
                for (RightRow rr : window) {
                    if (!rr.chr.equals(lChr)) continue;
                    if (rr.pos <= lPos && rr.end > lPos) {
                        matches.add(rr.data);
                    }
                }

                currentLeft = new String[lCols];
                for (int c = 0; c < lCols; c++) {
                    ColumnVector v = leftBatch.column(c);
                    currentLeft[c] = v.isNull(leftRow) ? "" : v.getString(leftRow);
                }
                matchIdx = 0;
                advanceLeft();
            }

            if (n == 0) { exhausted = true; return; }
            pending = RowBatchBuilder.build(model, outSchema, outRows, n);
        }
    }
}
