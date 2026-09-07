package org.gorpipe.gornew.physical;

import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.ExecutionContext;
import org.gorpipe.gornew.api.NullBitmap;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.RowModel;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.api.StringColumn;
import org.gorpipe.gornew.api.IntColumn;
import org.gorpipe.gornew.api.DoubleColumn;
import org.gorpipe.gornew.api.BooleanColumn;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

public final class SelectionExec implements PhysicalPlan {
    private final PhysicalPlan input;
    private final PhysicalExpr predicate;
    private final AtomicLong rowsOut = new AtomicLong();

    public SelectionExec(PhysicalPlan input, PhysicalExpr predicate) {
        this.input = input;
        this.predicate = predicate;
    }

    @Override
    public Schema schema() {
        return input.schema();
    }

    @Override
    public CloseableBatchIterator execute(ExecutionContext ctx) {
        CloseableBatchIterator inner = input.execute(ctx);
        RowModel model = ctx.rowModel();
        return new CloseableBatchIterator() {
            RecordBatch next;

            @Override
            public boolean hasNext() {
                while (next == null && inner.hasNext()) {
                    RecordBatch b = inner.next();
                    RecordBatch filtered = filter(b, model);
                    if (filtered.rowCount() > 0) {
                        next = filtered;
                    } else {
                        // Nothing survived the predicate. The batch still has to be released —
                        // it is a fresh allocation whenever any row was dropped.
                        filtered.close();
                    }
                }
                return next != null;
            }

            @Override
            public RecordBatch next() {
                if (!hasNext()) throw new java.util.NoSuchElementException();
                RecordBatch out = next;
                next = null;
                rowsOut.addAndGet(out.rowCount());
                return out;
            }

            @Override
            public void close() {
                inner.close();
            }
        };
    }

    private RecordBatch filter(RecordBatch batch, RowModel model) {
        ColumnVector predVec = predicate.evaluate(batch);
        int n = batch.rowCount();
        int[] keep = new int[n];
        int kept = 0;
        for (int i = 0; i < n; i++) {
            if (!predVec.isNull(i) && predVec.getBoolean(i)) {
                keep[kept++] = i;
            }
        }
        // Every row survived: hand the input straight through, ownership included.
        if (kept == n) return batch;
        List<ColumnVector> out = new ArrayList<>(batch.schema().size());
        for (int c = 0; c < batch.schema().size(); c++) {
            out.add(gather(batch.column(c), keep, kept, batch.schema().field(c).type()));
        }
        // gather() copied what it needed, so the input can go.
        RecordBatch result = model.wrap(batch.schema(), out, kept);
        batch.close();
        return result;
    }

    private static ColumnVector gather(ColumnVector src, int[] idx, int n, DataType type) {
        NullBitmap nulls = new NullBitmap(n);
        switch (type) {
            case STRING -> {
                String[] arr = new String[n];
                for (int i = 0; i < n; i++) {
                    int s = idx[i];
                    if (src.isNull(s)) nulls.setNull(i);
                    else arr[i] = src.getString(s);
                }
                return new StringColumn(arr, nulls);
            }
            case INT -> {
                int[] arr = new int[n];
                for (int i = 0; i < n; i++) {
                    int s = idx[i];
                    if (src.isNull(s)) nulls.setNull(i);
                    else arr[i] = src.getInt(s);
                }
                return new IntColumn(arr, nulls);
            }
            case LONG, DOUBLE -> {
                double[] arr = new double[n];
                for (int i = 0; i < n; i++) {
                    int s = idx[i];
                    if (src.isNull(s)) nulls.setNull(i);
                    else arr[i] = src.getDouble(s);
                }
                return new DoubleColumn(arr, nulls);
            }
            case BOOLEAN -> {
                boolean[] arr = new boolean[n];
                for (int i = 0; i < n; i++) {
                    int s = idx[i];
                    if (src.isNull(s)) nulls.setNull(i);
                    else arr[i] = src.getBoolean(s);
                }
                return new BooleanColumn(arr, nulls);
            }
        }
        throw new IllegalStateException();
    }

    @Override
    public List<PhysicalPlan> children() {
        return List.of(input);
    }

    @Override
    public long rowsOut() {
        return rowsOut.get();
    }

    @Override
    public String toString() {
        return "SelectionExec";
    }
}
