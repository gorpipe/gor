package org.gorpipe.gornew.physical;

import org.gorpipe.gornew.api.BooleanColumn;
import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.DoubleColumn;
import org.gorpipe.gornew.api.ExecutionContext;
import org.gorpipe.gornew.api.IntColumn;
import org.gorpipe.gornew.api.NullBitmap;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.RowModel;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.api.StringColumn;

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
            this.leftCur = new Cursor(left);
            this.rightCur = new Cursor(right);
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

            Builders bs = new Builders(outSchema, OUT_BATCH_SIZE);
            int n = 0;
            while (n < OUT_BATCH_SIZE && (leftCur.hasRow() || rightCur.hasRow())) {
                Cursor chosen;
                if (!leftCur.hasRow()) chosen = rightCur;
                else if (!rightCur.hasRow()) chosen = leftCur;
                else {
                    int cmp = compareByKey(leftCur, rightCur);
                    chosen = cmp <= 0 ? leftCur : rightCur;
                }
                bs.copyRow(chosen.batch, chosen.row, n);
                chosen.advance();
                n++;
            }
            if (n == 0) return;
            pending = bs.build(n, model);
        }

        private int compareByKey(Cursor a, Cursor b) {
            String ac = a.batch.column(0).getString(a.row);
            String bc = b.batch.column(0).getString(b.row);
            int cmp = ac.compareTo(bc);
            if (cmp != 0) return cmp;
            return Integer.compare(a.batch.column(1).getInt(a.row), b.batch.column(1).getInt(b.row));
        }

        @Override
        public void close() {
            closed = true;
            leftCur.close();
            rightCur.close();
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

        boolean hasRow() {
            return batch != null && row < batch.rowCount();
        }

        void advance() {
            if (batch != null) row++;
            while (batch == null || row >= batch.rowCount()) {
                release();
                if (!it.hasNext()) return;
                batch = it.next();
                row = 0;
            }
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

    private static final class Builders {
        final Schema schema;
        final int cap;
        final Object[] cols;
        final NullBitmap[] nulls;

        Builders(Schema schema, int cap) {
            this.schema = schema;
            this.cap = cap;
            this.cols = new Object[schema.size()];
            this.nulls = new NullBitmap[schema.size()];
            for (int c = 0; c < schema.size(); c++) {
                nulls[c] = new NullBitmap(cap);
                cols[c] = switch (schema.field(c).type()) {
                    case STRING -> new String[cap];
                    case INT -> new int[cap];
                    case LONG, DOUBLE -> new double[cap];
                    case BOOLEAN -> new boolean[cap];
                };
            }
        }

        void copyRow(RecordBatch src, int srcRow, int dstRow) {
            for (int c = 0; c < schema.size(); c++) {
                ColumnVector v = src.column(c);
                if (v.isNull(srcRow)) {
                    nulls[c].setNull(dstRow);
                    continue;
                }
                switch (schema.field(c).type()) {
                    case STRING -> ((String[]) cols[c])[dstRow] = v.getString(srcRow);
                    case INT -> ((int[]) cols[c])[dstRow] = v.getInt(srcRow);
                    case LONG, DOUBLE -> ((double[]) cols[c])[dstRow] = v.getDouble(srcRow);
                    case BOOLEAN -> ((boolean[]) cols[c])[dstRow] = v.getBoolean(srcRow);
                }
            }
        }

        RecordBatch build(int n, RowModel model) {
            List<ColumnVector> out = new ArrayList<>(schema.size());
            for (int c = 0; c < schema.size(); c++) {
                DataType t = schema.field(c).type();
                NullBitmap nb = n == cap ? nulls[c] : truncate(nulls[c], n);
                out.add(switch (t) {
                    case STRING -> new StringColumn(trimS((String[]) cols[c], n), nb);
                    case INT -> new IntColumn(trimI((int[]) cols[c], n), nb);
                    case LONG, DOUBLE -> new DoubleColumn(trimD((double[]) cols[c], n), nb);
                    case BOOLEAN -> new BooleanColumn(trimB((boolean[]) cols[c], n), nb);
                });
            }
            return model.wrap(schema, out, n);
        }

        private static NullBitmap truncate(NullBitmap src, int n) {
            NullBitmap out = new NullBitmap(n);
            for (int i = 0; i < n; i++) if (src.isNull(i)) out.setNull(i);
            return out;
        }

        private static String[] trimS(String[] a, int n) { if (n == a.length) return a; String[] o = new String[n]; System.arraycopy(a, 0, o, 0, n); return o; }
        private static int[] trimI(int[] a, int n) { if (n == a.length) return a; int[] o = new int[n]; System.arraycopy(a, 0, o, 0, n); return o; }
        private static double[] trimD(double[] a, int n) { if (n == a.length) return a; double[] o = new double[n]; System.arraycopy(a, 0, o, 0, n); return o; }
        private static boolean[] trimB(boolean[] a, int n) { if (n == a.length) return a; boolean[] o = new boolean[n]; System.arraycopy(a, 0, o, 0, n); return o; }
    }
}
