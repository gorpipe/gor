package org.gorpipe.gornew.physical;

import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.ExecutionContext;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.RowModel;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.api.kernels.CopyKernel;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * MAP of a text file: each row's key looked up in the file's {@link MapTable}, and the values
 * added after the row's cells. For MULTIMAP a key on several lines of the file gives a row for
 * each, in the file's order. Where the input keeps its rows as lines, an output row is put
 * together as one line — the row as read, then each value after a tab — and handed over whole;
 * otherwise it is written a cell at a time.
 */
public final class MapExec implements PhysicalPlan {
    private final PhysicalPlan input;
    private final Schema outSchema;
    private final int[] keyCols;
    private final Supplier<Map<String, MapTable.Entry>> table;
    private final MapTable.Entry missing;
    private final boolean caseInsensitive;
    private final AtomicLong rowsOut = new AtomicLong();

    /** @param missing the values of a row whose key is not there, or null to drop the row */
    public MapExec(PhysicalPlan input, Schema outSchema, int[] keyCols,
                   Supplier<Map<String, MapTable.Entry>> table, String missing, int added,
                   boolean caseInsensitive) {
        this.input = input;
        this.outSchema = outSchema;
        this.keyCols = keyCols.clone();
        this.table = table;
        if (missing == null) {
            this.missing = null;
        } else {
            String[] m = new String[added];
            Arrays.fill(m, missing);
            this.missing = MapTable.Entry.of(m);
        }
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
        Map<String, MapTable.Entry> lookup = table.get();
        int inCols = input.schema().size();
        DataType[] inTypes = BatchCopy.typesOf(input.schema());
        int outCols = outSchema.size();
        return new CloseableBatchIterator() {
            RecordBatch next;
            byte[] line = new byte[256];
            final int[] ends = new int[outCols];
            final StringBuilder key = new StringBuilder();

            @Override
            public boolean hasNext() {
                while (next == null && inner.hasNext()) {
                    try (RecordBatch b = inner.next()) {
                        next = mapped(b);
                    }
                }
                return next != null;
            }

            @Override
            public RecordBatch next() {
                if (!hasNext()) throw new java.util.NoSuchElementException();
                RecordBatch b = next;
                next = null;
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

            private RecordBatch mapped(RecordBatch b) {
                int rows = b.rowCount();
                boolean lines = LineRows.has(b);
                // Each row's entries, looked up once; a MULTIMAP row may make several.
                MapTable.Entry[] found = new MapTable.Entry[rows];
                long total = 0;
                for (int r = 0; r < rows; r++) {
                    MapTable.Entry e = lookup.get(keyOf(b, r));
                    if (e == null) e = missing;
                    found[r] = e;
                    for (MapTable.Entry x = e; x != null; x = x.more()) total++;
                }
                if (total == 0) return null;
                if (total > Integer.MAX_VALUE - 8) {
                    throw new IllegalStateException("MULTIMAP makes more rows of a batch than a batch can hold");
                }
                try (RowModel.BatchBuilder builder = model.newBuilder(outSchema, (int) total)) {
                    int n = 0;
                    boolean asLines = lines;
                    for (int r = 0; r < rows; r++) {
                        for (MapTable.Entry e = found[r]; e != null; e = e.more()) {
                            if (asLines && writeLine(builder, b, r, e, n)) {
                                n++;
                                continue;
                            }
                            asLines = false;
                            for (int c = 0; c < inCols; c++) {
                                BatchCopy.copyCell(builder, c, n, b.column(c), r, inTypes[c], copy);
                            }
                            int from = 0;
                            for (int k = 0; k < e.ends().length; k++) {
                                builder.setFromText(inCols + k, n, e.bytes(), from, e.ends()[k]);
                                from = e.ends()[k] + 1;
                            }
                            n++;
                        }
                    }
                    if (n == 0) return null;
                    rowsOut.addAndGet(n);
                    return builder.build(n);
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

            /** The row's line as read, then each value after a tab, handed to the builder whole. */
            private boolean writeLine(RowModel.BatchBuilder builder, RecordBatch b, int r,
                                      MapTable.Entry e, int n) {
                byte[] src = LineRows.block(b);
                int from = LineRows.rowStart(b, r);
                int len = LineRows.cellEnd(b, inCols - 1, r) - from;
                int need = len + 1 + e.bytes().length;
                if (need > line.length) line = Arrays.copyOf(line, Math.max(line.length * 2, need));
                System.arraycopy(src, from, line, 0, len);
                for (int c = 0; c < inCols; c++) ends[c] = LineRows.cellEnd(b, c, r) - from;
                line[len] = '\t';
                System.arraycopy(e.bytes(), 0, line, len + 1, e.bytes().length);
                for (int k = 0; k < e.ends().length; k++) ends[inCols + k] = len + 1 + e.ends()[k];
                return builder.appendLine(n, line, 0, ends, 0);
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
        return "MapExec";
    }
}
