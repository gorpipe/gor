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
        return new VarJoinIt(leftPlan.execute(ctx), rightPlan.execute(ctx));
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
        private final CloseableBatchIterator leftIt;
        private final CloseableBatchIterator rightIt;
        private RecordBatch leftBatch;
        private int leftRow;
        private RecordBatch rightBatch;
        private int rightRow;
        private boolean rightConsumed = false;

        // Sliding window: list of right rows as (batchRef, rowIndex) pairs.
        private final List<RecordBatch> windowBatches = new ArrayList<>();
        private final List<Integer> windowRows = new ArrayList<>();

        // For current left row: extracted data + matching right data
        private String[] currentLeft = null;
        private final List<String[]> matches = new ArrayList<>();
        private int matchIdx = 0;

        private RecordBatch pending = null;
        private boolean exhausted = false;

        VarJoinIt(CloseableBatchIterator leftIt, CloseableBatchIterator rightIt) {
            this.leftIt = leftIt;
            this.rightIt = rightIt;
            // Prime the left and right cursors
            if (leftIt.hasNext()) { leftBatch = leftIt.next(); leftRow = 0; }
            if (rightIt.hasNext()) { rightBatch = rightIt.next(); rightRow = 0; }
        }

        private boolean hasLeft() { return leftBatch != null && leftRow < leftBatch.rowCount(); }
        private boolean hasRight() {
            if (rightConsumed) return false;
            if (rightBatch != null && rightRow < rightBatch.rowCount()) return true;
            // Try to load next batch
            if (rightIt.hasNext()) { rightBatch = rightIt.next(); rightRow = 0; return rightRow < rightBatch.rowCount(); }
            rightConsumed = true;
            return false;
        }

        private void advanceLeft() {
            if (leftBatch != null && leftRow + 1 < leftBatch.rowCount()) {
                leftRow++;
            } else if (leftIt.hasNext()) {
                leftBatch = leftIt.next(); leftRow = 0;
            } else {
                leftBatch = null;
            }
        }

        private void advanceRight() {
            if (rightBatch != null && rightRow + 1 < rightBatch.rowCount()) {
                rightRow++;
            } else if (rightIt.hasNext()) {
                rightBatch = rightIt.next(); rightRow = 0;
            } else {
                rightBatch = null; rightConsumed = true;
            }
        }

        @Override
        public boolean hasNext() { buildIfNeeded(); return pending != null; }

        @Override
        public RecordBatch next() {
            if (!hasNext()) throw new NoSuchElementException();
            RecordBatch b = pending; pending = null; return b;
        }

        @Override public void close() { leftIt.close(); rightIt.close(); }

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
                    int rPos = rightBatch.column(1).getInt(rightRow);
                    if (cmp == 0 && rPos > lPos) break; // right pos past left pos
                    // Add to sliding window
                    windowBatches.add(rightBatch);
                    windowRows.add(rightRow);
                    advanceRight();
                }

                // Expire window entries whose interval has ended (corrected version)
                int writeIdx = 0;
                for (int i = 0; i < windowBatches.size(); i++) {
                    RecordBatch rb = windowBatches.get(i);
                    int rr = windowRows.get(i);
                    String rChr = rb.column(0).getString(rr);
                    int rEnd = intervalEnd(rb, rr);
                    // Keep if: different chr (not yet reached) OR interval still covers future positions
                    if (rChr.compareTo(lChr) > 0 || (rChr.equals(lChr) && rEnd > lPos)) {
                        if (writeIdx != i) {
                            windowBatches.set(writeIdx, rb);
                            windowRows.set(writeIdx, rr);
                        }
                        writeIdx++;
                    }
                }
                while (windowBatches.size() > writeIdx) windowBatches.remove(windowBatches.size() - 1);
                while (windowRows.size() > writeIdx) windowRows.remove(windowRows.size() - 1);

                // Collect matching right rows: right.chr == left.chr AND rPos <= lPos AND rEnd > lPos
                matches.clear();
                for (int i = 0; i < windowBatches.size(); i++) {
                    RecordBatch rb = windowBatches.get(i);
                    int rr = windowRows.get(i);
                    String rChr = rb.column(0).getString(rr);
                    if (!rChr.equals(lChr)) continue;
                    int rPos = rb.column(1).getInt(rr);
                    int rEnd = intervalEnd(rb, rr);
                    if (rPos <= lPos && rEnd > lPos) {
                        String[] rd = new String[rExtra];
                        for (int c = 0; c < rExtra; c++) {
                            ColumnVector v = rb.column(c + 2);
                            rd[c] = v.isNull(rr) ? "" : v.getString(rr);
                        }
                        matches.add(rd);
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
            // Build output RecordBatch
            Schema outS = outSchema;
            List<ColumnVector> cols = new ArrayList<>(outS.size());
            for (int c = 0; c < outS.size(); c++) {
                DataType t = outS.field(c).type();
                NullBitmap nb = new NullBitmap(n);
                if (t == DataType.INT) {
                    int[] vals = new int[n];
                    for (int r = 0; r < n; r++) {
                        String s = outRows[r][c];
                        if (s == null || s.isEmpty()) nb.setNull(r);
                        else vals[r] = Integer.parseInt(s);
                    }
                    cols.add(new IntColumn(vals, nb));
                } else {
                    String[] vals = new String[n];
                    for (int r = 0; r < n; r++) vals[r] = outRows[r][c] != null ? outRows[r][c] : "";
                    cols.add(new StringColumn(vals, nb));
                }
            }
            pending = new RecordBatch(outS, cols, n);
        }
    }
}
