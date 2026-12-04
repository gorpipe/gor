package org.gorpipe.gornew.physical;

import org.gorpipe.gornew.api.BooleanColumn;
import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.DoubleColumn;
import org.gorpipe.gornew.api.ExecutionContext;
import org.gorpipe.gornew.api.Field;
import org.gorpipe.gornew.api.IntColumn;
import org.gorpipe.gornew.api.NullBitmap;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.api.StringColumn;
import org.gorpipe.gornew.api.kernels.Kernels;
import org.gorpipe.gornew.api.kernels.PositionKernel;
import org.gorpipe.gornew.api.kernels.RunKernel;

import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;

public final class JoinExec implements PhysicalPlan {

    /** Rows per output batch, as configured when this step was planned. */

    private final PhysicalPlan leftPlan;
    private final PhysicalPlan rightPlan;
    private final Schema outSchema;
    private final boolean leftOuter;
    private final String emptyValue;

    public JoinExec(PhysicalPlan leftPlan, PhysicalPlan rightPlan,
                    Schema outSchema, boolean leftOuter, String emptyValue) {
        this.leftPlan = leftPlan;
        this.rightPlan = rightPlan;
        this.outSchema = outSchema;
        this.leftOuter = leftOuter;
        this.emptyValue = emptyValue;
    }

    @Override public Schema schema() { return outSchema; }
    @Override public List<PhysicalPlan> children() { return List.of(leftPlan, rightPlan); }
    @Override public long rowsOut() { return 0; }

    @Override
    public CloseableBatchIterator execute(ExecutionContext ctx) {
        return new JoinIt(leftPlan.execute(ctx), rightPlan.execute(ctx), ctx.rowModel(), ctx.defaultBatchSize());
    }

    @Override
    public String toString() {
        return "JoinExec(" + (leftOuter ? "left-outer" : "inner") + ")";
    }

    // Number of non-key (non-Chrom/Pos) columns in the right schema.
    private int rightDataCols() {
        return rightPlan.schema().size() - 2;
    }

    private final class JoinIt implements CloseableBatchIterator {
        /** Rows per output batch: the query's batch size. */
        private final int batchRows;
        private final Cursor left;
        private final Cursor right;
        // right rows at current matching key; each is String[rightDataCols]
        // Right rows sharing the current key, and the left row being crossed with them. Both are
        // column buffers: holding them as text meant every number was rendered and then parsed
        // back when the output batch was built.
        private final RowBuffer rightBuf = RowBuffer.withoutPositions(rightPlan.schema(), 64);
        /**
         * The key the buffered right rows were gathered at, held as its parts.
         *
         * Building it as "chr\tpos" meant a concatenation and an integer rendered to text for
         * every left row, twice over — once to remember the key and once to compare against it.
         * The cursor hands back the same chromosome string for every row of a run, so comparing
         * the parts is a reference check and an integer compare.
         */
        private String keyChrom = null;
        private int keyPos;
        private boolean haveLeft = false;
        /** The left side's column types, read once rather than per cell. */
        private final DataType[] leftTypes = BatchCopy.typesOf(leftPlan.schema());
        /** How the model moves a value across without taking it apart, if it can. */
        private final org.gorpipe.gornew.api.kernels.CopyKernel copy;
        private int rightBufIdx = 0;
        /**
         * The right rows at the current key, in order: an index into {@link #rightBuf}, or
         * {@code -1 - i} for row {@code i} of those kept as line bytes. A right side read as lines
         * keeps each row as the bytes of its cells after Chrom and Pos, which a left row kept as a
         * line is joined to as bytes, without either being taken apart into cells.
         */
        private int[] rightRef = new int[64];
        private int rightCount = 0;
        private final int leftWidth = leftPlan.schema().size();
        private final int extra = rightDataCols();
        private byte[] rightLines = new byte[1 << 12];
        private int rightLinesUsed = 0;
        private int[] rightLineStart = new int[64];
        /** Where each right line row's cells end, {@link #extra} to a row. */
        private int[] rightLineEnds = new int[64 * Math.max(1, extra)];
        private int rightLineCount = 0;
        /** Whether output rows are written as lines: the output is the left row then the right's rest. */
        private final boolean joinsLines = outSchema.size() == leftWidth + extra;
        /** Whether the batch being built still takes lines; it stops at its first row that is not one. */
        private boolean linesOut;
        private byte[] pairLine = new byte[256];
        private final int[] pairEnds = new int[leftWidth + extra];
        private RecordBatch pending = null;
        private boolean exhausted = false;

        /**
         * Left rows whose cells are still to be written: output rows {@code pickFrom} onward take
         * rows {@code picks} of {@code pickBatch}, in order.
         *
         * A pair's left cells used to be copied one at a time as the pair was made, every column
         * of the left row for every right row it met. They are instead noted and copied a column
         * at a time once a stretch is complete — as MERGE copies — which is where a model that
         * holds columns, Arrow above all, copies cheaply. The stretch ends before the left cursor
         * leaves its batch, which closes it, and before anything else writes a left cell. Right
         * cells are deferred the same way ({@link #deferRight}), the right batches held until
         * their rows are written.
         *
         * Only for a model that does not need a row's cells written together.
         */
        private final boolean deferLeft;
        private int[] picks;
        private int pickCount;
        private int pickFrom;
        private RecordBatch pickBatch;

        /**
         * Right rows kept where they lie rather than copied into {@link #rightBuf}: for each
         * buffered right row, the batch it is in, or null when it was copied. Their cells are
         * written a column at a time, as the left's are ({@link #rPicks}), so a model holding
         * columns moves them vector to vector. Only for a batch without lines, which the line
         * path above already joins as bytes.
         */
        private final boolean deferRight;
        private RecordBatch[] rightSrc = new RecordBatch[64];
        private int[] rightSrcRow = new int[64];
        private final DataType[] rightTypes = BatchCopy.typesOf(rightPlan.schema());
        /** Right rows whose cells are still to be written: output rows {@code rPickFrom} on. */
        private int[] rPicks;
        private int rPickCount;
        private int rPickFrom;
        private RecordBatch rPickBatch;
        /**
         * Right batches the cursor has moved past that kept rows still point into: closed once
         * neither the buffered rows nor a stretch waiting to be written refers to them.
         */
        private final List<RecordBatch> heldRight = new ArrayList<>();

        private final org.gorpipe.gornew.api.RowModel model;

        JoinIt(CloseableBatchIterator leftIt, CloseableBatchIterator rightIt,
               org.gorpipe.gornew.api.RowModel model, int batchRows) {
            this.batchRows = batchRows;
            this.model = model;
            this.copy = model.kernel(org.gorpipe.gornew.api.kernels.CopyKernel.class)
                    .orElseGet(org.gorpipe.gornew.api.kernels.Kernels::genericCopy);
            // Resolved once and shared: the model does not change mid-query.
            PositionKernel positionKernel = model.kernel(PositionKernel.class)
                    .orElseGet(Kernels::genericPositions);
            RunKernel runKernel = model.kernel(RunKernel.class).orElseGet(Kernels::genericRun);
            this.left = new Cursor(leftIt, positionKernel, runKernel, null);
            this.right = new Cursor(rightIt, positionKernel, runKernel, heldRight);
            this.deferLeft = !model.prefersRowOrder();
            this.picks = deferLeft ? new int[Math.max(1, batchRows)] : null;
            this.deferRight = deferLeft;
            this.rPicks = deferRight ? new int[Math.max(1, batchRows)] : null;
        }

        /** Copies the noted right rows' cells into their output rows, a column at a time. */
        private void flushRight(org.gorpipe.gornew.api.RowModel.BatchBuilder builder) {
            if (rPickCount == 0) return;
            for (int k = 0; k < extra; k++) {
                ColumnVector v = rPickBatch.column(k + 2);
                int col = leftWidth + k;
                if (builder.copyPickedColumn(col, v, v, rPicks, 0, rPickCount, rPickFrom)) continue;
                for (int i = 0; i < rPickCount; i++) {
                    BatchCopy.copyCell(builder, col, rPickFrom + i, v, rPicks[i], rightTypes[k + 2], copy);
                }
            }
            rPickCount = 0;
            rPickBatch = null;
        }

        /** Notes right row {@code row} of {@code src} for output row {@code n}. */
        private void pickRight(org.gorpipe.gornew.api.RowModel.BatchBuilder builder, int n,
                               RecordBatch src, int row) {
            if (rPickCount > 0 && (rPickBatch != src || rPickFrom + rPickCount != n)) {
                flushRight(builder);
            }
            if (rPickCount == 0) {
                rPickBatch = src;
                rPickFrom = n;
            }
            rPicks[rPickCount++] = row;
        }

        /** Closes the right batches nothing points into any more; called with no stretch waiting. */
        private void releaseHeld() {
            for (int i = heldRight.size() - 1; i >= 0; i--) {
                RecordBatch b = heldRight.get(i);
                boolean used = false;
                for (int j = 0; j < rightCount && !used; j++) used = rightSrc[j] == b;
                if (!used) {
                    heldRight.remove(i);
                    b.close();
                }
            }
        }

        /** Copies the noted left rows into their output rows, a column at a time. */
        private void flushLeft(org.gorpipe.gornew.api.RowModel.BatchBuilder builder) {
            if (pickCount == 0) return;
            // Every pick is a row of the first batch; the same batch is passed as the second so
            // that a model copying a stretch whole, which wants both sides, takes it.
            BatchCopy.copyPicked(builder, leftTypes, pickBatch, pickBatch, picks, pickCount,
                    pickFrom, false, copy);
            pickCount = 0;
            pickBatch = null;
        }

        /** Notes the held left row for output row {@code n}, ending the stretch if it cannot join it. */
        private void pickLeft(org.gorpipe.gornew.api.RowModel.BatchBuilder builder, int n) {
            if (pickCount > 0 && (pickBatch != left.batch || pickFrom + pickCount != n)) {
                flushLeft(builder);
            }
            if (pickCount == 0) {
                pickBatch = left.batch;
                pickFrom = n;
            }
            picks[pickCount++] = left.row;
        }

        /** Moves the left cursor on, first writing out the rows it is about to let go of. */
        private void advanceLeft(org.gorpipe.gornew.api.RowModel.BatchBuilder builder) {
            if (pickCount > 0 && left.row + 1 >= left.batch.rowCount()) flushLeft(builder);
            left.advance();
        }

        @Override
        public boolean hasNext() {
            buildIfNeeded();
            return pending != null;
        }

        @Override
        public RecordBatch next() {
            if (!hasNext()) throw new NoSuchElementException();
            RecordBatch b = pending;
            pending = null;
            return b;
        }

        @Override
        public void close() {
            left.close();
            // Closing the cursor may hand it one more batch to hold, so the held go last.
            right.close();
            for (RecordBatch b : heldRight) b.close();
            heldRight.clear();
        }

        private void buildIfNeeded() {
            if (pending != null || exhausted) return;
            int leftCols = leftPlan.schema().size();
            int extraRight = rightDataCols();
            // pre-allocate row buffers
            // Rows are written straight into the query's model rather than buffered as text.
            try (org.gorpipe.gornew.api.RowModel.BatchBuilder builder =
                         model.newBuilder(outSchema, batchRows)) {
            int n = 0;
            linesOut = joinsLines;

            while (n < batchRows) {
                // If we're in the middle of a cross-product, emit next pair
                if (haveLeft && rightBufIdx < rightCount) {
                    writePair(builder, n, leftCols, extraRight);
                    rightBufIdx++;
                    n++;
                    continue;
                }

                // Cross-product for this left row is done; advance left
                if (haveLeft) {
                    haveLeft = false;
                    advanceLeft(builder);
                }

                if (!left.hasRow()) { exhausted = true; break; }

                // Reuse buffered right rows if next left row is at the same (chr, pos)
                if (rightCount > 0 && keyChrom != null) {
                    if (left.pos() == keyPos && keyChrom.equals(left.chr())) {
                        holdLeft();
                        rightBufIdx = 0;
                        continue;
                    }
                    keyChrom = null;
                }

                if (!right.hasRow()) {
                    if (leftOuter) {
                        emitLeftOuter(builder, n, leftCols, extraRight);
                        n++;
                        advanceLeft(builder);
                    } else {
                        exhausted = true;
                    }
                    break;
                }

                int cmp = compareKey(left, right);
                if (cmp == 0) {
                    // buffer all right rows at this key
                    String rightChr = right.chr();
                    int rightPos = right.pos();
                    clearRight();
                    while (right.hasRow() && right.chr().equals(rightChr) && right.pos() == rightPos) {
                        addRight(right.batch, right.row);
                        right.advance();
                    }
                    keyChrom = left.chr();
                    keyPos = left.pos();
                    holdLeft();
                    rightBufIdx = 0;
                    // don't advance left yet — will advance after cross-product done
                } else if (cmp < 0) {
                    // left key < right key
                    if (leftOuter) {
                        emitLeftOuter(builder, n, leftCols, extraRight);
                        n++;
                    }
                    advanceLeft(builder);
                } else {
                    // left key > right key
                    right.advance();
                }
            }

            flushLeft(builder);
            flushRight(builder);
            releaseHeld();
            if (n == 0) { exhausted = true; return; }
            pending = builder.build(n);
            }
        }

        private void clearRight() {
            // The batches stay held until no waiting stretch points into them either.
            java.util.Arrays.fill(rightSrc, 0, rightCount, null);
            rightBuf.clear();
            rightCount = 0;
            rightLineCount = 0;
            rightLinesUsed = 0;
        }

        /** Buffers a right row at the current key: as line bytes when its batch has lines. */
        private void addRight(RecordBatch b, int r) {
            if (rightCount == rightRef.length) {
                rightRef = java.util.Arrays.copyOf(rightRef, rightCount * 2);
                rightSrc = java.util.Arrays.copyOf(rightSrc, rightCount * 2);
                rightSrcRow = java.util.Arrays.copyOf(rightSrcRow, rightCount * 2);
            }
            rightSrc[rightCount] = null;
            if (deferRight && !LineRows.has(b) && b.schema().size() == extra + 2) {
                // Kept where it is; the cursor hands the batch over rather than closing it.
                rightSrc[rightCount] = b;
                rightSrcRow[rightCount] = r;
                rightRef[rightCount++] = 0;
                right.keep = true;
                return;
            }
            if (!LineRows.has(b) || b.schema().size() != extra + 2) {
                rightBuf.addRow(b, r);
                rightRef[rightCount++] = rightBuf.size() - 1;
                return;
            }
            int i = rightLineCount++;
            if (i == rightLineStart.length) {
                rightLineStart = java.util.Arrays.copyOf(rightLineStart, i * 2);
                rightLineEnds = java.util.Arrays.copyOf(rightLineEnds, i * 2 * Math.max(1, extra));
            }
            int from = extra == 0 ? 0 : LineRows.cellEnd(b, 1, r) + 1;
            int to = extra == 0 ? 0 : LineRows.cellEnd(b, extra + 1, r);
            int len = to - from;
            if (rightLinesUsed + len > rightLines.length) {
                rightLines = java.util.Arrays.copyOf(rightLines,
                        Math.max(rightLines.length * 2, rightLinesUsed + len));
            }
            if (len > 0) System.arraycopy(LineRows.block(b), from, rightLines, rightLinesUsed, len);
            int shift = rightLinesUsed - from;
            rightLineStart[i] = rightLinesUsed;
            for (int k = 0; k < extra; k++) {
                rightLineEnds[i * extra + k] = LineRows.cellEnd(b, k + 2, r) + shift;
            }
            rightLinesUsed += len;
            rightRef[rightCount++] = -1 - i;
        }

        /** Writes the held left row joined to the right row at {@link #rightBufIdx}. */
        private void writePair(org.gorpipe.gornew.api.RowModel.BatchBuilder builder,
                               int n, int leftCols, int extraRight) {
            RecordBatch src = rightSrc[rightBufIdx];
            if (src != null) {
                pickLeft(builder, n);
                pickRight(builder, n, src, rightSrcRow[rightBufIdx]);
                return;
            }
            // Anything else writes right cells directly, after the stretch waiting to be written.
            flushRight(builder);
            int ref = rightRef[rightBufIdx];
            if (ref < 0 && linesOut && LineRows.has(left.batch)) {
                flushLeft(builder);
                if (appendPairLine(builder, n, -1 - ref)) return;
                linesOut = false;
            }
            if (deferLeft) {
                pickLeft(builder, n);
            } else {
                for (int c = 0; c < leftCols; c++) {
                    BatchCopy.copyCell(builder, c, n, left.batch.column(c), left.row, leftTypes[c], copy);
                }
            }
            for (int k = 0; k < extraRight; k++) {
                if (ref >= 0) {
                    rightBuf.writeCell(builder, k + 2, ref, leftCols + k, n);
                    continue;
                }
                int i = -1 - ref;
                int from = k == 0 ? rightLineStart[i] : rightLineEnds[i * extra + k - 1] + 1;
                int to = rightLineEnds[i * extra + k];
                // An empty cell of a line is null, as it was in the batch it came from.
                if (from == to) builder.setNull(leftCols + k, n);
                else builder.setFromText(leftCols + k, n, rightLines, from, to);
            }
        }

        /** The left row's line, a tab, and right line row {@code i}'s rest, as one output line. */
        private boolean appendPairLine(org.gorpipe.gornew.api.RowModel.BatchBuilder builder, int n, int i) {
            RecordBatch lb = left.batch;
            int r = left.row;
            int ls = LineRows.rowStart(lb, r);
            int leftLen = LineRows.cellEnd(lb, leftWidth - 1, r) - ls;
            int rs = rightLineStart[i];
            int rightLen = extra == 0 ? 0 : rightLineEnds[i * extra + extra - 1] - rs;
            int len = leftLen + (extra == 0 ? 0 : 1 + rightLen);
            if (pairLine.length < len) pairLine = new byte[Integer.highestOneBit(len) * 2];
            System.arraycopy(LineRows.block(lb), ls, pairLine, 0, leftLen);
            for (int c = 0; c < leftWidth; c++) pairEnds[c] = LineRows.cellEnd(lb, c, r) - ls;
            if (extra > 0) {
                pairLine[leftLen] = '\t';
                System.arraycopy(rightLines, rs, pairLine, leftLen + 1, rightLen);
                int shift = leftLen + 1 - rs;
                for (int k = 0; k < extra; k++) pairEnds[leftWidth + k] = rightLineEnds[i * extra + k] + shift;
            }
            return builder.appendLine(n, pairLine, 0, pairEnds, 0);
        }

        private int compareKey(Cursor a, Cursor b) {
            int c = a.chr().compareTo(b.chr());
            if (c != 0) return c;
            return Integer.compare(a.pos(), b.pos());
        }

        /**
         * Marks the left row as the one the cross-product is pairing.
         *
         * Its cells used to be copied into a one-row buffer first, on the grounds that the batch
         * they live in had to be free to go. It does not: the left cursor only advances once the
         * product is finished, so the row stays where it is and is read from there.
         */
        private void holdLeft() {
            haveLeft = true;
        }

        /**
         * Writes a left row with the right side filled by {@code -e}, for LEFTJOIN.
         *
         * The fill goes through setFromText because {@code -e} is a text value the model has to
         * interpret per column type — that is what the previous text-buffered path did, and
         * substituting a null here would change what a non-empty {@code -e} produces.
         */
        private void emitLeftOuter(org.gorpipe.gornew.api.RowModel.BatchBuilder builder,
                                   int dstRow, int leftCols, int extraRight) {
            flushLeft(builder);
            flushRight(builder);
            Schema leftSchema = leftPlan.schema();
            for (int c = 0; c < leftCols; c++) {
                BatchCopy.copyCell(builder, c, dstRow, left.batch.column(c), left.row,
                        leftSchema.field(c).type(), copy);
            }
            for (int k = 0; k < extraRight; k++) {
                builder.setFromText(leftCols + k, dstRow, emptyValue);
            }
        }
    }

    private static final class Cursor {
        private final PositionKernel positions;
        private final RunKernel runs;
        /** Positions of the current batch, filled when it is loaded. */
        private long[] positionValues = new long[0];
        private String chrom;
        private int chromRunEnd;
        final CloseableBatchIterator it;
        RecordBatch batch;
        int row;
        /** Where a batch goes instead of being closed when {@link #keep} is set, or null. */
        private final List<RecordBatch> keeper;
        /** Set when rows of the current batch are kept: it is handed to {@link #keeper} on release. */
        boolean keep;

        Cursor(CloseableBatchIterator it, PositionKernel positions, RunKernel runs,
               List<RecordBatch> keeper) {
            this.it = it;
            this.positions = positions;
            this.runs = runs;
            this.keeper = keeper;
            advance();
        }

        boolean hasRow() { return batch != null && row < batch.rowCount(); }

        /**
         * The current chromosome, read once per run of equal values rather than per call.
         *
         * The join asks for this several times per row — for its key, for the comparison, and to
         * decide whether the right side still matches — and under a model that keeps text as bytes
         * every call built a String.
         */
        String chr() {
            if (row >= chromRunEnd) {
                ColumnVector chrCol = batch.column(0);
                chromRunEnd = runs.runEnd(chrCol, row, batch.rowCount());
                chrom = chrCol.getString(row);
            }
            return chrom;
        }

        /** The current position, from the array the kernel filled when the batch arrived. */
        int pos() {
            return (int) positionValues[row];
        }

        void advance() {
            if (batch != null) row++;
            while (batch == null || row >= batch.rowCount()) {
                release();
                if (!it.hasNext()) return;
                batch = it.next();
                row = 0;
                int rows = batch.rowCount();
                if (positionValues.length < rows) positionValues = new long[rows];
                positions.positions(batch.column(1), 0, rows, positionValues);
                chromRunEnd = 0;
                chrom = null;
            }
        }

        /**
         * Lets the current batch go: closed, or handed to the keeper when rows of it are kept.
         */
        private void release() {
            if (batch != null) {
                if (keep && keeper != null) keeper.add(batch);
                else batch.close();
                keep = false;
                batch = null;
            }
        }

        void close() {
            release();
            it.close();
        }
    }
}
