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

public final class CalcExec implements PhysicalPlan {
    private final PhysicalPlan input;
    private final PhysicalExpr expr;
    private final Schema outSchema;
    private final AtomicLong rowsOut = new AtomicLong();

    public CalcExec(PhysicalPlan input, PhysicalExpr expr, Schema outSchema) {
        this.input = input;
        this.expr = expr;
        this.outSchema = outSchema;
    }

    @Override
    public Schema schema() {
        return outSchema;
    }

    @Override
    public CloseableBatchIterator execute(ExecutionContext ctx) {
        CloseableBatchIterator inner = input.execute(ctx);
        RowModel model = ctx.rowModel();
        return new CloseableBatchIterator() {
            @Override
            public boolean hasNext() {
                return inner.hasNext();
            }

            @Override
            public RecordBatch next() {
                RecordBatch b = inner.next();
                ColumnVector newCol = expr.evaluate(b);
                List<ColumnVector> cols = new ArrayList<>(b.schema().size() + 1);
                for (int c = 0; c < b.schema().size(); c++) cols.add(b.column(c));
                cols.add(newCol);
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
        return "CalcExec(" + outSchema.field(outSchema.size() - 1).name() + ")";
    }
}
