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
    /** Rows per output batch, as configured when this step was planned. */

    private final PhysicalPlan leftPlan;
    private final PhysicalPlan rightPlan;
    private final Schema outSchema;
    private final boolean ordered;
    /** Each side's own columns after Chrom and Pos, in its own order: the text a tie is broken on. */
    private final int[] leftTie;
    private final int[] rightTie;
    /** Whether both sides' rest is the output's columns after Chrom and Pos, in order. */
    private final boolean wholeRest;
    private final AtomicLong rowsOut = new AtomicLong();

    /** Two inputs of the output's own shape. */
    public MergeExec(PhysicalPlan leftPlan, PhysicalPlan rightPlan, Schema outSchema) {
        this(leftPlan, rightPlan, outSchema, rest(outSchema), rest(outSchema));
    }

    /**
     * @param leftTie  where the left input's own columns after Chrom and Pos are in the output,
     *                 in the input's order; likewise {@code rightTie}
     */
    public MergeExec(PhysicalPlan leftPlan, PhysicalPlan rightPlan, Schema outSchema,
                     int[] leftTie, int[] rightTie) {
        this.leftPlan = leftPlan;
        this.rightPlan = rightPlan;
        this.outSchema = outSchema;
        this.ordered = outSchema.genomicOrdered();
        this.leftTie = leftTie.clone();
        this.rightTie = rightTie.clone();
        this.wholeRest = java.util.Arrays.equals(this.leftTie, rest(outSchema))
                && java.util.Arrays.equals(this.rightTie, rest(outSchema));
    }

    private static int[] rest(Schema s) {
        int[] cols = new int[Math.max(0, s.size() - 2)];
        for (int i = 0; i < cols.length; i++) cols[i] = i + 2;
        return cols;
    }

    @Override
    public Schema schema() {
        return outSchema;
    }

    @Override
    public CloseableBatchIterator execute(ExecutionContext ctx) {
        CloseableBatchIterator left = leftPlan.execute(ctx);
        CloseableBatchIterator right = rightPlan.execute(ctx);
        return ordered ? new OrderedMergeIt(left, right, ctx.rowModel(), ctx.defaultBatchSize()) : new ConcatIt(left, right);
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
        /** Rows per output batch: the query's batch size. */
        private final int batchRows;
        private final Cursor leftCur;
        private final Cursor rightCur;
        private RecordBatch pending;
        private boolean closed = false;

        private final RowModel model;
        /** The output's column types, read once rather than per cell. */
        private final DataType[] types = BatchCopy.typesOf(outSchema);
        /** Whether the model wants its batches filled a row at a time rather than a column. */
        private final boolean rowOrder;
        /** How the model moves a value across without taking it apart, if it can. */
        private final org.gorpipe.gornew.api.kernels.CopyKernel copy;
        /** Whether a batch of either input can stand as an output batch unchanged. */
        private final boolean sameShape;
        /** Each planned output row: where in its side's batch, and which side that is. */
        private final int[] picks;

        OrderedMergeIt(CloseableBatchIterator left, CloseableBatchIterator right, RowModel model, int batchRows) {
            this.batchRows = batchRows;
            this.picks = new int[batchRows];
            this.model = model;
            // Resolved once and shared by both sides: the model does not change mid-query.
            PositionKernel positions = model.kernel(PositionKernel.class)
                    .orElseGet(Kernels::genericPositions);
            RunKernel runs = model.kernel(RunKernel.class).orElseGet(Kernels::genericRun);
            this.leftCur = new Cursor(left, positions, runs);
            this.rightCur = new Cursor(right, positions, runs);
            this.sameShape = outSchema.equals(leftPlan.schema())
                    && outSchema.equals(rightPlan.schema());
            this.rowOrder = model.prefersRowOrder();
            this.copy = model.kernel(org.gorpipe.gornew.api.kernels.CopyKernel.class)
                    .orElseGet(org.gorpipe.gornew.api.kernels.Kernels::genericCopy);
            this.render = model.kernel(org.gorpipe.gornew.api.kernels.RenderKernel.class)
                    .orElseGet(org.gorpipe.gornew.api.kernels.Kernels::genericRender);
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

        /**
         * Fills the next output batch.
         *
         * The work is in two parts. Deciding the order is a row-at-a-time business — it compares
         * keys, and which side wins can change every row. Moving the data is not: once the order
         * is known, the cells can be copied a column at a time, which is where a wide row wants
         * to be copied, since the type switch and the column lookup then happen once per column
         * rather than once per cell.
         *
         * So a stretch of output rows is planned first, as a side and a row number each, and
         * only then copied. A stretch runs until the output batch is full or until one of the
         * two input batches is used up, because a cursor that moves to its next batch closes the
         * one it was reading.
         */
        private void ensureBuilt() {
            if (pending != null || closed) return;
            if (!leftCur.hasRow() && !rightCur.hasRow()) return;
            if (passThrough()) return;

            // Rows go straight into the query's model; assembling heap arrays first would cost a
            // second full copy of the batch under a model that is not heap-backed.
            try (RowModel.BatchBuilder builder = model.newBuilder(outSchema, batchRows)) {
                int n = 0;
                while (n < batchRows && (leftCur.hasRow() || rightCur.hasRow())) {
                    if (leftCur.hasRow() && rightCur.hasRow()) {
                        n += fillSegment(builder, n);
                        // A side that has just rolled on to a fresh batch which the other side
                        // sits entirely behind can have that batch handed over whole, and only
                        // while no rows of it have been copied. Cutting this output batch short
                        // to allow that trades a partly filled batch for a copy of a full one.
                        if (candidate() != null) break;
                        continue;
                    }
                    // One side is done. Finish the batch the other is part way through and stop
                    // there, short though the output batch may be: the batches after it then
                    // start at their first row, which is what lets them be handed over whole
                    // rather than copied. Filling this one to the brim instead would leave every
                    // later batch straddling two of the input's, and none of them could be.
                    n += finishBatch(builder, n);
                    break;
                }
                if (n == 0) return;
                pending = builder.build(n);
            }
        }

        /**
         * Hands a whole input batch over untouched, when every row of it comes next.
         *
         * A batch that is entirely ahead of whatever the other side is holding is already in the
         * order the merge wants and already in the query's own model, so copying it would only
         * produce the batch that is already there. That is the ordinary case when two inputs
         * cover different regions — the far side sits still for a whole batch at a time — and it
         * is the whole of the tail once one input has ended.
         *
         * Only a batch the merge has not read part of qualifies, and only when the two inputs
         * have the output's own shape.
         */
        private boolean passThrough() {
            if (!sameShape) return false;
            Cursor take = candidate();
            if (take == null) return false;
            pending = take.takeBatch();
            return pending != null;
        }

        /** The side whose current batch can go as it stands, or null if neither can. */
        private Cursor candidate() {
            boolean haveLeft = leftCur.hasRow();
            boolean haveRight = rightCur.hasRow();
            if (haveLeft && leftCur.row == 0) {
                // A tie in position is decided by the rows' text, so only a batch that ends
                // strictly before the right one's row can go whole.
                if (!haveRight) return leftCur;
                String rightChrom = rightCur.chromosomeAt(rightCur.row);
                long rightPos = rightCur.positionAt(rightCur.row);
                if (leftCur.endsAtOrBefore(rightChrom, rightPos)
                        && !leftCur.endsAt(rightChrom, rightPos)) {
                    return leftCur;
                }
            }
            if (haveRight && rightCur.row == 0) {
                if (!haveLeft) return rightCur;
                String leftChrom = leftCur.chromosomeAt(leftCur.row);
                long leftPos = leftCur.positionAt(leftCur.row);
                // Strictly before: a right row level with the left one comes after it.
                if (rightCur.endsAtOrBefore(leftChrom, leftPos)
                        && !rightCur.endsAt(leftChrom, leftPos)) {
                    return rightCur;
                }
            }
            return null;
        }

        /**
         * Plans and copies one stretch of output rows, returning how many it wrote.
         *
         * Both cursors stay inside the batches they are on: the run stops at whichever batch ends
         * first, and the cursors are moved on afterwards, once the rows have been copied out.
         */
        private int fillSegment(RowModel.BatchBuilder builder, int dstFrom) {
            RecordBatch lb = leftCur.batch;
            RecordBatch rb = rightCur.batch;
            int room = batchRows - dstFrom;
            int lrow = leftCur.row;
            int rrow = rightCur.row;
            int lEnd = lb.rowCount();
            int rEnd = rb.rowCount();
            int m = 0;
            while (m < room && lrow < lEnd && rrow < rEnd) {
                // A right row goes first only when it is strictly before: a full tie goes left.
                boolean takeLeft = compareRows(leftCur, lrow, rightCur, rrow) <= 0;
                picks[m] = takeLeft ? lrow++ : (rrow++ | BatchCopy.FROM_B);
                m++;
            }
            BatchCopy.copyPicked(builder, types, lb, rb, picks, m, dstFrom, rowOrder, copy);
            leftCur.skip(lrow - leftCur.row);
            rightCur.skip(rrow - rightCur.row);
            return m;
        }

        /**
         * Copies what is left of the batch the remaining side is on, in one run.
         *
         * Its rows are in order already — there is nothing left to interleave them with — so the
         * only question is how they are moved, and a run of them moves a column at a time.
         */
        private int finishBatch(RowModel.BatchBuilder builder, int dstFrom) {
            Cursor only = leftCur.hasRow() ? leftCur : rightCur;
            int count = Math.min(batchRows - dstFrom, only.batch.rowCount() - only.row);
            BatchCopy.copyRun(builder, types, only.batch, only.row, count, dstFrom, rowOrder, copy);
            only.skip(count);
            return count;
        }

        /**
         * Orders a left row against a right one, as old gorpipe's MERGE does: by chromosome, then
         * position, then the rest of each row as the text its own input has it.
         */
        private int compareRows(Cursor a, int aRow, Cursor b, int bRow) {
            int cmp = a.chromosomeAt(aRow).compareTo(b.chromosomeAt(bRow));
            if (cmp != 0) return cmp;
            cmp = java.lang.Long.compare(a.positionAt(aRow), b.positionAt(bRow));
            if (cmp != 0) return cmp;
            return compareRest(a.batch, aRow, b.batch, bRow);
        }

        /**
         * Orders the rest of two rows — each side's own columns after Chrom and Pos, in its own
         * order — as their tab-separated text would order, a cell at a time and without building
         * the text: cells compare as text, an empty cell before any other, and a row whose cells
         * run out first before the other.
         */
        private int compareRest(RecordBatch a, int aRow, RecordBatch b, int bRow) {
            // Two lines with every column in place: the rest of each row is one span of bytes,
            // tabs included, which is exactly the text old gorpipe compares.
            if (wholeRest) {
                byte[] al = linesOf(a);
                byte[] bl = linesOf(b);
                if (al != null && bl != null) {
                    return java.util.Arrays.compareUnsigned(al, restStart(a, aRow), rowEnd(a, aRow),
                            bl, restStart(b, bRow), rowEnd(b, bRow));
                }
            }
            int n = Math.min(leftTie.length, rightTie.length);
            tieColumns(a, b, n);
            for (int i = 0; i < n; i++) {
                ColumnVector va = tieA[i];
                ColumnVector vb = tieB[i];
                if (tieText[i] != null) {
                    // Arrow text on both sides: compared where it lies, by address.
                    int cmp = tieText[i].compareCell(aRow, tieTextB[i], bRow);
                    if (cmp != 0) return cmp;
                    continue;
                }
                if (tieInPlace[i]) {
                    // Text of the same kind compares where it lies, or as the Strings it holds.
                    boolean aEmpty = va.isNull(aRow) || isEmpty(va, aRow);
                    boolean bEmpty = vb.isNull(bRow) || isEmpty(vb, bRow);
                    int cmp = aEmpty || bEmpty ? Boolean.compare(!aEmpty, !bEmpty)
                            : va.compareString(aRow, vb, bRow);
                    if (cmp != 0) return cmp;
                    continue;
                }
                // Numbers held as numbers, the same type on both sides: equal values print alike, so
                // they compare equal without being written out — which is most of a tie in practice.
                // Only values that differ are compared as the text they print as.
                DataType ta = va.type();
                if (tieNumeric[i]) {
                    boolean an = va.isNull(aRow);
                    boolean bn = vb.isNull(bRow);
                    if (an && bn) continue;
                    if (!an && !bn && (ta == DataType.DOUBLE
                            ? Double.doubleToLongBits(va.getDouble(aRow)) == Double.doubleToLongBits(vb.getDouble(bRow))
                            : va.getLong(aRow) == vb.getLong(bRow))) {
                        continue;
                    }
                }
                int la = va.isNull(aRow) ? 0 : bytesOf(va, aRow, 0);
                int lb = vb.isNull(bRow) ? 0 : bytesOf(vb, bRow, 1);
                int cmp = la >= 0 && lb >= 0
                        ? java.util.Arrays.compareUnsigned(cell[0], 0, la, cell[1], 0, lb)
                        : textOf(va, aRow).compareTo(textOf(vb, bRow));
                if (cmp != 0) return cmp;
            }
            return Integer.compare(leftTie.length, rightTie.length);
        }

        /** The batches {@link #tieA} and {@link #tieB} were read from. */
        private RecordBatch tieFromA;
        private RecordBatch tieFromB;
        /** The tie-breaking columns of the two batches being compared, in tie order. */
        private ColumnVector[] tieA = new ColumnVector[0];
        private ColumnVector[] tieB = new ColumnVector[0];
        /** Per tie column: text of one kind compared where it lies; numbers of one type. */
        private boolean[] tieInPlace = new boolean[0];
        private boolean[] tieNumeric = new boolean[0];
        /** Per tie column, when both sides are Arrow text: their buffers, else null. */
        private org.gorpipe.gornew.arrow.ArrowColumns.TextCells[] tieText =
                new org.gorpipe.gornew.arrow.ArrowColumns.TextCells[0];
        private org.gorpipe.gornew.arrow.ArrowColumns.TextCells[] tieTextB =
                new org.gorpipe.gornew.arrow.ArrowColumns.TextCells[0];

        /**
         * Looks up the tie-breaking columns of a pair of batches and how each compares — once
         * for the pair, rather than for every row, which is what a tie on every row cost.
         */
        private void tieColumns(RecordBatch a, RecordBatch b, int n) {
            if (a == tieFromA && b == tieFromB) return;
            if (tieA.length != n) {
                tieA = new ColumnVector[n];
                tieB = new ColumnVector[n];
                tieInPlace = new boolean[n];
                tieNumeric = new boolean[n];
                tieText = new org.gorpipe.gornew.arrow.ArrowColumns.TextCells[n];
                tieTextB = new org.gorpipe.gornew.arrow.ArrowColumns.TextCells[n];
            }
            for (int i = 0; i < n; i++) {
                ColumnVector va = a.column(leftTie[i]);
                ColumnVector vb = b.column(rightTie[i]);
                tieA[i] = va;
                tieB[i] = vb;
                tieInPlace[i] = va.getClass() == vb.getClass() && comparesInPlace(va);
                var ta8 = org.gorpipe.gornew.arrow.ArrowColumns.textCells(va);
                var tb8 = ta8 == null ? null : org.gorpipe.gornew.arrow.ArrowColumns.textCells(vb);
                tieText[i] = tb8 == null ? null : ta8;
                tieTextB[i] = tb8;
                DataType ta = va.type();
                tieNumeric[i] = !tieInPlace[i] && ta == vb.type() && !va.holdsText()
                        && !vb.holdsText()
                        && (ta == DataType.INT || ta == DataType.LONG || ta == DataType.DOUBLE);
            }
            tieFromA = a;
            tieFromB = b;
        }

        /**
         * The block a batch keeps its rows in as whole lines, every column in place, or null: line
         * batches, and heap batches read from text that nothing has rewritten.
         */
        private byte[] linesOf(RecordBatch b) {
            if (b.schema().size() != outSchema.size()) return null;
            if (b instanceof org.gorpipe.gornew.line.LineRecordBatch l) return l.block();
            if (b instanceof org.gorpipe.gornew.api.HeapRecordBatch h && h.hasLines()) return h.lines();
            return null;
        }

        /** Where row {@code r}'s cells after Chrom and Pos begin, in a batch {@link #linesOf} gave. */
        private static int restStart(RecordBatch b, int r) {
            if (b instanceof org.gorpipe.gornew.line.LineRecordBatch l) return l.restStart(r);
            return ((org.gorpipe.gornew.api.HeapRecordBatch) b).restStart(r);
        }

        private static int rowEnd(RecordBatch b, int r) {
            return b instanceof org.gorpipe.gornew.line.LineRecordBatch l ? l.rowEnd(r)
                    : ((org.gorpipe.gornew.api.HeapRecordBatch) b).rowEnds()[r];
        }

        private final org.gorpipe.gornew.api.kernels.RenderKernel render;

        /** One reused buffer per side, for a cell's bytes. */
        private final byte[][] cell = {new byte[64], new byte[64]};

        /**
         * A cell's text as UTF-8 bytes in {@code cell[side]}, returning how many, or -1 when it
         * cannot be had without a String: text is copied as it is held, a whole number written
         * out in digits.
         */
        private int bytesOf(ColumnVector v, int row, int side) {
            if (v.holdsText()) {
                int len = v.byteLength(row);
                if (cell[side].length < len) cell[side] = new byte[Integer.highestOneBit(len) * 2];
                return v.copyBytes(row, cell[side], 0);
            }
            // Anything else as the model would write it out, which is the text old gorpipe has.
            int bound = Math.max(64, render.upperBound(v, row));
            if (cell[side].length < bound) cell[side] = new byte[Integer.highestOneBit(bound) * 2];
            int written = render.render(v, row, cell[side], 0);
            if (written != org.gorpipe.gornew.api.kernels.RenderKernel.DECLINED) return written;
            DataType t = v.type();
            if (t == DataType.INT || t == DataType.LONG) {
                return org.gorpipe.gornew.api.Digits.write(v.getLong(row), cell[side], 0);
            }
            return -1;
        }

        /**
         * Whether a column's text compares where it lies, cheaply: heap bytes or Strings. An
         * Arrow buffer is read a checked byte at a time that way, so its cells are copied out in
         * one go and compared as bytes instead.
         */
        private static boolean comparesInPlace(ColumnVector v) {
            return v instanceof org.gorpipe.gornew.api.TextColumn
                    || v instanceof org.gorpipe.gornew.line.LineColumn
                    || v instanceof org.gorpipe.gornew.api.StringColumn
                    || org.gorpipe.gornew.arrow.ArrowColumns.comparesInPlace(v);
        }

        private static boolean isEmpty(ColumnVector v, int row) {
            if (v.holdsText()) return v.byteLength(row) == 0;
            String s = v.getString(row);
            return s == null || s.isEmpty();
        }

        private static String textOf(ColumnVector v, int row) {
            if (v.isNull(row)) return "";
            String s = v.getString(row);
            return s == null ? "" : s;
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

        /** Any row of the current batch's position, from the array rather than the column. */
        long positionAt(int r) {
            return pos[r];
        }

        /**
         * Any row of the current batch's chromosome, read once per run of equal values.
         *
         * The merge asks about rows ahead of where the cursor stands while it plans, but always
         * forwards, so the run being tracked only ever has to move on.
         */
        String chromosomeAt(int r) {
            if (r >= chromRunEnd || chrom == null) {
                ColumnVector chrCol = batch.column(0);
                chromRunEnd = runs.runEnd(chrCol, r, batch.rowCount());
                chrom = chrCol.getString(r);
            }
            return chrom;
        }

        /**
         * Moves on by {@code count} rows of the current batch, loading the next when it runs out.
         *
         * The batch is only released here, once the rows taken from it have been copied out.
         */
        void skip(int count) {
            row += count;
            if (row >= batch.rowCount()) advance();
        }

        /**
         * Whether every row of the current batch is at or before {@code (chrom, pos)}.
         *
         * The last row settles it, the batch being ordered. It is read straight from the column
         * rather than through {@link #chromosomeAt}, whose run only ever moves forwards and which
         * asking about the last row would carry past everything in between.
         */
        boolean endsAtOrBefore(String chrom, long pos) {
            int last = batch.rowCount() - 1;
            int cmp = batch.column(0).getString(last).compareTo(chrom);
            if (cmp != 0) return cmp < 0;
            return this.pos[last] <= pos;
        }

        /** Whether the current batch's last row sits exactly on {@code (chrom, pos)}. */
        boolean endsAt(String chrom, long pos) {
            int last = batch.rowCount() - 1;
            return this.pos[last] == pos && batch.column(0).getString(last).equals(chrom);
        }

        /** Whether the cursor still has rows in the batch it is on. */
        boolean hasRowInBatch() {
            return batch != null && row < batch.rowCount();
        }

        /**
         * Hands the current batch to the caller and moves to the next.
         *
         * Ownership goes with it: the cursor forgets the batch rather than closing it, so the
         * caller is the one that has to.
         */
        RecordBatch takeBatch() {
            RecordBatch taken = batch;
            batch = null;
            advance();
            return taken;
        }

        void advance() {
            // skip() and takeBatch() have already moved past their rows; only a bare advance
            // steps one row on of its own accord.
            if (batch != null && row < batch.rowCount()) row++;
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
