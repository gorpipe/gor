package org.gorpipe.gornew.physical;

import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.ExecutionContext;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.RowModel;
import org.gorpipe.gornew.api.Schema;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

public final class ProjectionExec implements PhysicalPlan {
    private final PhysicalPlan input;
    private final int[] indexes;
    private final Schema outSchema;
    private final AtomicLong rowsOut = new AtomicLong();

    public ProjectionExec(PhysicalPlan input, int[] indexes, Schema outSchema) {
        this.input = input;
        this.indexes = indexes;
        this.outSchema = outSchema;
    }

    @Override
    public Schema schema() {
        return outSchema;
    }

    @Override
    public CloseableBatchIterator execute(ExecutionContext ctx) {
        return projected(input.execute(ctx), ctx.rowModel());
    }

    @Override
    public CloseableBatchIterator executeFrom(ExecutionContext ctx, String chrom, int start) {
        CloseableBatchIterator inner = input.executeFrom(ctx, chrom, start);
        return inner == null ? null : projected(inner, ctx.rowModel());
    }

    private CloseableBatchIterator projected(CloseableBatchIterator inner, RowModel model) {
        return new CloseableBatchIterator() {
            @Override
            public boolean hasNext() {
                return inner.hasNext();
            }

            @Override
            public RecordBatch next() {
                RecordBatch b = inner.next();
                List<ColumnVector> cols = new ArrayList<>(indexes.length);
                for (int idx : indexes) cols.add(b.column(idx));
                rowsOut.addAndGet(b.rowCount());
                return model.derive(outSchema, cols, b.rowCount(), b);
            }

            @Override
            public void close() {
                inner.close();
            }
        };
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
        return "ProjectionExec(" + String.join(",", outSchema.fields().stream().map(f -> f.name()).toList()) + ")";
    }
}
