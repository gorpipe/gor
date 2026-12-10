package org.gorpipe.gornew.physical;

import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.ExecutionContext;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.RowModel;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.api.kernels.CopyKernel;

import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * INSET (see {@link org.gorpipe.gornew.logical.InSet}): each row's key looked for in the file's
 * {@link MapTable}. As a filter the rows kept go on as a selection of their batch, or as the batch
 * itself when all are; with a column, every row is written with 1 or 0 after its cells.
 */
public final class InSetExec implements PhysicalPlan {
    private static final byte[] ONE = {'1'};
    private static final byte[] ZERO = {'0'};

    private final PhysicalPlan input;
    private final Schema outSchema;
    private final int[] keyCols;
    private final Supplier<? extends Map<String, ?>> table;
    private final boolean negate;
    private final boolean column;
    private final boolean caseInsensitive;
    private final AtomicLong rowsOut = new AtomicLong();

    public InSetExec(PhysicalPlan input, Schema outSchema, int[] keyCols,
                     Supplier<? extends Map<String, ?>> table, boolean negate, boolean column,
                     boolean caseInsensitive) {
        this.input = input;
        this.outSchema = outSchema;
        this.keyCols = keyCols.clone();
        this.table = table;
        this.negate = negate;
        this.column = column;
        this.caseInsensitive = caseInsensitive;
    }

    @Override
    public Schema schema() {
        return outSchema;
    }

    @Override
    public CloseableBatchIterator execute(ExecutionContext ctx) {
        CloseableBatchIterator inner = input.execute(ctx);
        RowModel model = ctx.rowModel();
        CopyKernel copy = model.kernel(CopyKernel.class).orElse(null);
        Map<String, ?> set = table.get();
        AppendedRows appended = column ? new AppendedRows(input.schema(), 1, copy) : null;
        return new CloseableBatchIterator() {
            RecordBatch next;
            final StringBuilder key = new StringBuilder();
            final int[] one = {1};

            @Override
            public boolean hasNext() {
                while (next == null && inner.hasNext()) {
                    RecordBatch b = inner.next();
                    next = column ? marked(b) : kept(b);
                }
                return next != null;
            }

            @Override
            public RecordBatch next() {
                if (!hasNext()) throw new NoSuchElementException();
                RecordBatch b = next;
                next = null;
                rowsOut.addAndGet(b.rowCount());
                return b;
            }

            @Override
            public void close() {
                if (next != null) {
                    next.close();
                    next = null;
                }
                inner.close();
            }

            private boolean in(RecordBatch b, int r) {
                return set.containsKey(keyOf(b, r)) != negate;
            }

            /** The rows kept, as a view of the batch, or null when none is. */
            private RecordBatch kept(RecordBatch b) {
                int n = b.rowCount();
                int[] keep = new int[n];
                int k = 0;
                for (int r = 0; r < n; r++) if (in(b, r)) keep[k++] = r;
                if (k == n) return b;
                if (k == 0) {
                    b.close();
                    return null;
                }
                return SelectionVectorBatch.of(b, keep, k);
            }

            /** Every row, 1 or 0 after its cells. */
            private RecordBatch marked(RecordBatch b) {
                try (b) {
                    int n = b.rowCount();
                    if (n == 0) return null;
                    try (RowModel.BatchBuilder builder = model.newBuilder(outSchema, n)) {
                        for (int r = 0; r < n; r++) {
                            appended.write(builder, b, r, r, in(b, r) ? ONE : ZERO, one, 1);
                        }
                        return builder.build(n);
                    }
                }
            }

            private String keyOf(RecordBatch b, int r) {
                String k;
                if (keyCols.length == 1) {
                    k = text(b.column(keyCols[0]), r);
                } else {
                    key.setLength(0);
                    for (int i = 0; i < keyCols.length; i++) {
                        if (i > 0) key.append('\t');
                        key.append(text(b.column(keyCols[i]), r));
                    }
                    k = key.toString();
                }
                return caseInsensitive ? k.toUpperCase() : k;
            }
        };
    }

    /** A key cell as old gorpipe reads it: its text, an empty cell the empty string. */
    private static String text(ColumnVector v, int r) {
        return v.isNull(r) ? "" : v.getString(r);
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
        return column ? "InSetExec(-b)" : "InSetExec";
    }
}
