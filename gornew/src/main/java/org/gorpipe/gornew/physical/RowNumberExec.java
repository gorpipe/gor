package org.gorpipe.gornew.physical;

import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.ExecutionContext;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.RowModel;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.api.kernels.CopyKernel;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * ROWNUM: each row with its number after its cells, counted from 1 over the rows this plan
 * runs — or, with {@code -gc}, over the rows of its group, a group being the rows whose
 * {@code groupCols} cells are the same text. The number is old gorpipe's Int, and wraps as it does.
 */
public final class RowNumberExec implements PhysicalPlan {
    private final PhysicalPlan input;
    private final Schema outSchema;
    private final int[] groupCols;
    private final AtomicLong rowsOut = new AtomicLong();

    public RowNumberExec(PhysicalPlan input, Schema outSchema, int[] groupCols) {
        this.input = input;
        this.outSchema = outSchema;
        this.groupCols = groupCols.clone();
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
        AppendedRows rows = new AppendedRows(input.schema(), 1, copy);
        return new CloseableBatchIterator() {
            int count;
            final Map<String, int[]> groups = new HashMap<>();
            final StringBuilder key = new StringBuilder();
            final byte[] digits = new byte[11];
            final int[] ends = new int[1];

            @Override
            public boolean hasNext() {
                return inner.hasNext();
            }

            @Override
            public RecordBatch next() {
                try (RecordBatch b = inner.next()) {
                    int n = b.rowCount();
                    try (RowModel.BatchBuilder builder = model.newBuilder(outSchema, Math.max(1, n))) {
                        for (int r = 0; r < n; r++) {
                            int number = groupCols.length == 0 ? ++count : ++groups.computeIfAbsent(keyOf(b, r), k -> new int[1])[0];
                            ends[0] = render(number);
                            rows.write(builder, b, r, r, digits, ends, 1);
                        }
                        rowsOut.addAndGet(n);
                        return builder.build(n);
                    }
                }
            }

            @Override
            public void close() {
                inner.close();
            }

            private String keyOf(RecordBatch b, int r) {
                if (groupCols.length == 1) return text(b.column(groupCols[0]), r);
                key.setLength(0);
                for (int i = 0; i < groupCols.length; i++) {
                    if (i > 0) key.append('\t');
                    key.append(text(b.column(groupCols[i]), r));
                }
                return key.toString();
            }

            /** The number's digits at the start of {@link #digits}; returns how many bytes. */
            private int render(int number) {
                String s = Integer.toString(number);
                for (int i = 0; i < s.length(); i++) digits[i] = (byte) s.charAt(i);
                return s.length();
            }
        };
    }

    static String text(ColumnVector v, int r) {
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
        return groupCols.length == 0 ? "RowNumberExec" : "RowNumberExec(gc=" + groupCols.length + ")";
    }
}
