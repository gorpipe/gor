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
        private RecordBatch pending = null;
        private boolean exhausted = false;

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
            this.left = new Cursor(leftIt, positionKernel, runKernel);
            this.right = new Cursor(rightIt, positionKernel, runKernel);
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
            right.close();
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

            while (n < batchRows) {
                // If we're in the middle of a cross-product, emit next pair
                if (haveLeft && rightBufIdx < rightBuf.size()) {
                    for (int c = 0; c < leftCols; c++) {
                        BatchCopy.copyCell(builder, c, n, left.batch.column(c), left.row,
                                leftTypes[c], copy);
                    }
                    for (int k = 0; k < extraRight; k++) {
                        rightBuf.writeCell(builder, k + 2, rightBufIdx, leftCols + k, n);
                    }
                    rightBufIdx++;
                    n++;
                    continue;
                }

                // Cross-product for this left row is done; advance left
                if (haveLeft) {
                    haveLeft = false;
                    left.advance();
                }

                if (!left.hasRow()) { exhausted = true; break; }

                // Reuse buffered right rows if next left row is at the same (chr, pos)
                if (rightBuf.size() > 0 && keyChrom != null) {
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
                        left.advance();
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
                    rightBuf.clear();
                    while (right.hasRow() && right.chr().equals(rightChr) && right.pos() == rightPos) {
                        rightBuf.addRow(right.batch, right.row);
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
                    left.advance();
                } else {
                    // left key > right key
                    right.advance();
                }
            }

            if (n == 0) { exhausted = true; return; }
            pending = builder.build(n);
            }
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

        Cursor(CloseableBatchIterator it, PositionKernel positions, RunKernel runs) {
            this.it = it;
            this.positions = positions;
            this.runs = runs;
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

        /** Rows are copied into String[] before the cursor moves on, so the batch can go. */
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
