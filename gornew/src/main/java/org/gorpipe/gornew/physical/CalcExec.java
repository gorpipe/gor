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
            /** The failure of a row after the rows last passed on, raised if more is asked. */
            RuntimeException pending;

            @Override
            public boolean hasNext() {
                if (pending != null) {
                    RuntimeException p = pending;
                    pending = null;
                    throw p;
                }
                return inner.hasNext();
            }

            @Override
            public RecordBatch next() {
                if (!hasNext()) throw new java.util.NoSuchElementException();
                RecordBatch b = inner.next();
                ColumnVector newCol;
                try {
                    newCol = computed(expr.evaluate(b), b.rowCount());
                } catch (RuntimeException failed) {
                    // A row the expression fails on, as FLOAT of text that is not a number: the
                    // rows before it are passed on, as old gorpipe passes them on, and the batch
                    // is still this step's to release.
                    RowsBeforeFailure split = RowsBeforeFailure.of(expr, b,
                            org.gorpipe.gornew.api.kernels.Kernels.genericFilter(), failed);
                    if (split.before() == null) {
                        b.close();
                        throw split.failure();
                    }
                    b = split.before();
                    try {
                        newCol = computed(expr.evaluate(b), b.rowCount());
                    } catch (RuntimeException again) {
                        b.close();
                        throw again;
                    }
                    pending = split.failure();
                }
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

    /**
     * The expression's result as computed values, when it is still a column read through — what
     * {@code calc F Frac} gives. The old engine writes a CALC's value, not the cell it came from:
     * an empty Num is written 0, and a Frac spelled {@code 1.00} is written {@code 1.0}. A result
     * that is already a column of numbers is kept as it is.
     */
    static ColumnVector computed(ColumnVector v, int n) {
        org.gorpipe.gornew.api.DataType t = v.type();
        if (!t.isNumeric() || v.mayHaveNulls() || v instanceof org.gorpipe.gornew.api.IntColumn
                || v instanceof org.gorpipe.gornew.api.LongColumn
                || v instanceof org.gorpipe.gornew.api.DoubleColumn) {
            return v;
        }
        org.gorpipe.gornew.api.NullBitmap none = new org.gorpipe.gornew.api.NullBitmap(n);
        org.gorpipe.gornew.api.NumericArrays arrays =
                v instanceof org.gorpipe.gornew.api.NumericArrays na ? na : null;
        switch (t) {
            case INT -> {
                int[] out = new int[n];
                for (int i = 0; i < n; i++) out[i] = v.getInt(i);
                return new org.gorpipe.gornew.api.IntColumn(out, none);
            }
            case LONG -> {
                long[] a = arrays != null ? arrays.longValues() : null;
                long[] out = new long[n];
                if (a != null && a.length >= n) System.arraycopy(a, 0, out, 0, n);
                else for (int i = 0; i < n; i++) out[i] = v.getLong(i);
                return new org.gorpipe.gornew.api.LongColumn(out, none);
            }
            case DOUBLE -> {
                double[] a = arrays != null ? arrays.doubleValues() : null;
                double[] out = new double[n];
                if (a != null && a.length >= n) System.arraycopy(a, 0, out, 0, n);
                else for (int i = 0; i < n; i++) out[i] = v.getDouble(i);
                return new org.gorpipe.gornew.api.DoubleColumn(out, none);
            }
            default -> {
                return v;
            }
        }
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
