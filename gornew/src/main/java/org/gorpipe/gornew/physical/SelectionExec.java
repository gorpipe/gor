package org.gorpipe.gornew.physical;

import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.ExecutionContext;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.RowModel;
import org.gorpipe.gornew.api.Schema;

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

        // Gather the surviving rows straight into the query's model. Building heap arrays first
        // and wrapping them costs a second full copy under a model that is not heap-backed.
        Schema schema = batch.schema();
        int ncols = schema.size();
        RecordBatch result;
        try (RowModel.BatchBuilder builder = model.newBuilder(schema, kept)) {
            for (int c = 0; c < ncols; c++) {
                ColumnVector src = batch.column(c);
                switch (schema.field(c).type()) {
                    case STRING -> {
                        for (int i = 0; i < kept; i++) {
                            int r = keep[i];
                            if (src.isNull(r)) builder.setNull(c, i);
                            else builder.setString(c, i, src.getString(r));
                        }
                    }
                    case INT -> {
                        for (int i = 0; i < kept; i++) {
                            int r = keep[i];
                            if (src.isNull(r)) builder.setNull(c, i);
                            else builder.setInt(c, i, src.getInt(r));
                        }
                    }
                    case LONG -> {
                        for (int i = 0; i < kept; i++) {
                            int r = keep[i];
                            if (src.isNull(r)) builder.setNull(c, i);
                            else builder.setLong(c, i, src.getLong(r));
                        }
                    }
                    case DOUBLE -> {
                        for (int i = 0; i < kept; i++) {
                            int r = keep[i];
                            if (src.isNull(r)) builder.setNull(c, i);
                            else builder.setDouble(c, i, src.getDouble(r));
                        }
                    }
                    case BOOLEAN -> {
                        for (int i = 0; i < kept; i++) {
                            int r = keep[i];
                            if (src.isNull(r)) builder.setNull(c, i);
                            else builder.setBoolean(c, i, src.getBoolean(r));
                        }
                    }
                }
            }
            result = builder.build(kept);
        }
        // The surviving values are copied, so the input can go.
        batch.close();
        return result;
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
