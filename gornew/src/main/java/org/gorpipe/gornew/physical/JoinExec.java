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

import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;

public final class JoinExec implements PhysicalPlan {

    private static final int OUT_BATCH_SIZE = 1024;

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
        return new JoinIt(leftPlan.execute(ctx), rightPlan.execute(ctx), ctx.rowModel());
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
        private final Cursor left;
        private final Cursor right;
        // right rows at current matching key; each is String[rightDataCols]
        private final List<String[]> rightBuf = new ArrayList<>();
        // left row currently being cross-producted with rightBuf
        private String leftKey = null;   // "chr\tpos" of the left row in the cross-product
        private String[] leftRow = null; // full left row as String[leftCols]
        private int rightBufIdx = 0;
        private RecordBatch pending = null;
        private boolean exhausted = false;

        private final org.gorpipe.gornew.api.RowModel model;

        JoinIt(CloseableBatchIterator leftIt, CloseableBatchIterator rightIt,
               org.gorpipe.gornew.api.RowModel model) {
            this.model = model;
            this.left = new Cursor(leftIt);
            this.right = new Cursor(rightIt);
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
            String[][] outRows = new String[OUT_BATCH_SIZE][leftCols + extraRight];
            int n = 0;

            while (n < OUT_BATCH_SIZE) {
                // If we're in the middle of a cross-product, emit next pair
                if (leftRow != null && rightBufIdx < rightBuf.size()) {
                    System.arraycopy(leftRow, 0, outRows[n], 0, leftCols);
                    System.arraycopy(rightBuf.get(rightBufIdx), 0,
                                     outRows[n], leftCols, extraRight);
                    rightBufIdx++;
                    n++;
                    continue;
                }

                // Cross-product for this left row is done; advance left
                if (leftRow != null) {
                    leftRow = null;
                    left.advance();
                }

                if (!left.hasRow()) { exhausted = true; break; }

                // Reuse buffered right rows if next left row is at the same (chr, pos)
                if (!rightBuf.isEmpty() && leftKey != null) {
                    String newKey = left.chr() + "\t" + left.pos();
                    if (newKey.equals(leftKey)) {
                        leftRow = extractLeft();
                        rightBufIdx = 0;
                        continue;
                    } else {
                        leftKey = null;
                    }
                }

                if (!right.hasRow()) {
                    if (leftOuter) {
                        // emit left with empty right
                        String[] lr = extractLeft();
                        System.arraycopy(lr, 0, outRows[n], 0, leftCols);
                        fillEmpty(outRows[n], leftCols, extraRight);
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
                        rightBuf.add(extractRightData());
                        right.advance();
                    }
                    leftKey = left.chr() + "\t" + left.pos();
                    leftRow = extractLeft();
                    rightBufIdx = 0;
                    // don't advance left yet — will advance after cross-product done
                } else if (cmp < 0) {
                    // left key < right key
                    if (leftOuter) {
                        String[] lr = extractLeft();
                        System.arraycopy(lr, 0, outRows[n], 0, leftCols);
                        fillEmpty(outRows[n], leftCols, extraRight);
                        n++;
                    }
                    left.advance();
                } else {
                    // left key > right key
                    right.advance();
                }
            }

            if (n == 0) { exhausted = true; return; }
            pending = buildBatch(outRows, n, leftCols, extraRight, model);
        }

        private String[] extractLeft() {
            String[] row = new String[leftPlan.schema().size()];
            RecordBatch b = left.batch;
            int r = left.row;
            for (int c = 0; c < row.length; c++) {
                ColumnVector v = b.column(c);
                row[c] = v.isNull(r) ? "" : v.getString(r);
            }
            return row;
        }

        private String[] extractRightData() {
            int extras = rightDataCols();
            String[] row = new String[extras];
            RecordBatch b = right.batch;
            int r = right.row;
            for (int c = 0; c < extras; c++) {
                ColumnVector v = b.column(c + 2); // skip Chrom, Pos
                row[c] = v.isNull(r) ? "" : v.getString(r);
            }
            return row;
        }

        private void fillEmpty(String[] row, int from, int count) {
            for (int i = from; i < from + count; i++) row[i] = emptyValue;
        }

        private int compareKey(Cursor a, Cursor b) {
            int c = a.chr().compareTo(b.chr());
            if (c != 0) return c;
            return Integer.compare(a.pos(), b.pos());
        }

        private RecordBatch buildBatch(String[][] rows, int n, int leftCols, int extraRight,
                                       org.gorpipe.gornew.api.RowModel model) {
            Schema outS = outSchema;
            List<ColumnVector> cols = new ArrayList<>(outS.size());
            for (int c = 0; c < outS.size(); c++) {
                DataType t = outS.field(c).type();
                NullBitmap nb = new NullBitmap(n);
                switch (t) {
                    case INT -> {
                        int[] vals = new int[n];
                        for (int r = 0; r < n; r++) {
                            String s = rows[r][c];
                            if (s == null || s.isEmpty()) nb.setNull(r);
                            else vals[r] = Integer.parseInt(s);
                        }
                        cols.add(new IntColumn(vals, nb));
                    }
                    case DOUBLE, LONG -> {
                        double[] vals = new double[n];
                        for (int r = 0; r < n; r++) {
                            String s = rows[r][c];
                            if (s == null || s.isEmpty()) nb.setNull(r);
                            else vals[r] = Double.parseDouble(s);
                        }
                        cols.add(new DoubleColumn(vals, nb));
                    }
                    case BOOLEAN -> {
                        boolean[] vals = new boolean[n];
                        for (int r = 0; r < n; r++) {
                            String s = rows[r][c];
                            if (s == null || s.isEmpty()) nb.setNull(r);
                            else vals[r] = Boolean.parseBoolean(s);
                        }
                        cols.add(new BooleanColumn(vals, nb));
                    }
                    default -> {
                        String[] vals = new String[n];
                        for (int r = 0; r < n; r++) vals[r] = rows[r][c] != null ? rows[r][c] : "";
                        cols.add(new StringColumn(vals, nb));
                    }
                }
            }
            return model.wrap(outS, cols, n);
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

        boolean hasRow() { return batch != null && row < batch.rowCount(); }

        String chr() { return batch.column(0).getString(row); }
        int pos()    { return batch.column(1).getInt(row); }

        void advance() {
            if (batch != null) row++;
            while (batch == null || row >= batch.rowCount()) {
                release();
                if (!it.hasNext()) return;
                batch = it.next();
                row = 0;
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
