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

public final class LimitExec implements PhysicalPlan {
    private final PhysicalPlan input;
    private final long n;
    private final AtomicLong rowsOut = new AtomicLong();

    public LimitExec(PhysicalPlan input, long n) {
        this.input = input;
        this.n = n;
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
            long remaining = n;

            @Override
            public boolean hasNext() {
                return remaining > 0 && inner.hasNext();
            }

            @Override
            public RecordBatch next() {
                RecordBatch b = inner.next();
                RecordBatch out;
                if (b.rowCount() <= remaining) {
                    remaining -= b.rowCount();
                    out = b;
                } else {
                    out = truncate(b, (int) remaining, model);
                    remaining = 0;
                }
                rowsOut.addAndGet(out.rowCount());
                return out;
            }

            @Override
            public void close() {
                inner.close();
            }
        };
    }

    private static RecordBatch truncate(RecordBatch batch, int keep, RowModel model) {
        List<ColumnVector> out = new ArrayList<>(batch.schema().size());
        for (int c = 0; c < batch.schema().size(); c++) {
            out.add(slice(batch.column(c), keep, batch.schema().field(c).type()));
        }
        // slice() copied what it needed, so the input can go.
        RecordBatch result = model.wrap(batch.schema(), out, keep);
        batch.close();
        return result;
    }

    private static ColumnVector slice(ColumnVector src, int keep, DataType type) {
        NullBitmap nulls = new NullBitmap(keep);
        switch (type) {
            case STRING -> {
                String[] arr = new String[keep];
                for (int i = 0; i < keep; i++) {
                    if (src.isNull(i)) nulls.setNull(i);
                    else arr[i] = src.getString(i);
                }
                return new StringColumn(arr, nulls);
            }
            case INT -> {
                int[] arr = new int[keep];
                for (int i = 0; i < keep; i++) {
                    if (src.isNull(i)) nulls.setNull(i);
                    else arr[i] = src.getInt(i);
                }
                return new IntColumn(arr, nulls);
            }
            case LONG, DOUBLE -> {
                double[] arr = new double[keep];
                for (int i = 0; i < keep; i++) {
                    if (src.isNull(i)) nulls.setNull(i);
                    else arr[i] = src.getDouble(i);
                }
                return new DoubleColumn(arr, nulls);
            }
            case BOOLEAN -> {
                boolean[] arr = new boolean[keep];
                for (int i = 0; i < keep; i++) {
                    if (src.isNull(i)) nulls.setNull(i);
                    else arr[i] = src.getBoolean(i);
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
        return "LimitExec(" + n + ")";
    }
}
