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
import java.util.NoSuchElementException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

/**
 * SPLIT (see {@link org.gorpipe.gornew.logical.Split}): a row for each item of the lists in some
 * columns. A batch none of whose rows is split goes on as it is; otherwise the rows are written
 * into a new batch, each unsplit row whole and each split row once per item. Where the input keeps
 * its rows as lines, a split row is put together as a line — the row's own bytes with the item in
 * place of the cell — and handed over whole; otherwise it is written a cell at a time.
 */
public final class SplitExec implements PhysicalPlan {
    private final PhysicalPlan input;
    private final int[] cols;
    private final String separator;
    private final Pattern pattern;
    private final String empty;
    private final AtomicLong rowsOut = new AtomicLong();

    public SplitExec(PhysicalPlan input, int[] cols, String separator, String empty) {
        this.input = input;
        // Items are paired with the columns in the row's order, whatever order they were named in.
        this.cols = cols.clone();
        Arrays.sort(this.cols);
        this.separator = separator;
        this.pattern = Pattern.compile(separator);
        this.empty = empty;
    }

    @Override
    public Schema schema() {
        return input.schema();
    }

    @Override
    public CloseableBatchIterator execute(ExecutionContext ctx) {
        CloseableBatchIterator inner = input.execute(ctx);
        RowModel model = ctx.rowModel();
        CopyKernel copy = model.kernel(CopyKernel.class).orElse(null);
        Schema schema = input.schema();
        DataType[] types = BatchCopy.typesOf(schema);
        int width = schema.size();
        boolean several = cols.length > 1;
        boolean[] isSplit = new boolean[width];
        for (int c : cols) isSplit[c] = true;
        byte[] sepBytes = separator.getBytes(StandardCharsets.UTF_8);
        return new CloseableBatchIterator() {
            RecordBatch next;
            /** Each row's items, per split column, for the batch being split. */
            String[][][] items = new String[0][][];
            int[] counts = new int[0];
            byte[] cell = new byte[64];
            byte[] line = new byte[256];
            final int[] ends = new int[width];

            @Override
            public boolean hasNext() {
                while (next == null && inner.hasNext()) next = split(inner.next());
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

            /** The batch's rows split, or the batch itself when no row is. */
            private RecordBatch split(RecordBatch b) {
                int rows = b.rowCount();
                if (items.length < rows) {
                    items = new String[rows][][];
                    counts = new int[rows];
                }
                long total = 0;
                boolean any = false;
                for (int r = 0; r < rows; r++) {
                    int n = itemsOf(b, r);
                    counts[r] = n;
                    total += n;
                    any |= items[r] != null;
                }
                if (!any) return b;
                if (total > Integer.MAX_VALUE - 8) {
                    b.close();
                    throw new IllegalStateException("SPLIT makes more rows of a batch than a batch can hold");
                }
                try (b; RowModel.BatchBuilder builder = model.newBuilder(schema, (int) total)) {
                    int n = 0;
                    boolean asLines = true;
                    boolean lines = LineRows.has(b);
                    for (int r = 0; r < rows; r++) {
                        String[][] its = items[r];
                        if (its == null) {
                            if (!BatchCopy.copyWhole(builder, b, r, n)) {
                                for (int c = 0; c < width; c++) {
                                    BatchCopy.copyCell(builder, c, n, b.column(c), r, types[c], copy);
                                }
                            }
                            n++;
                            continue;
                        }
                        for (int j = 0; j < counts[r]; j++, n++) {
                            if (asLines && writeLine(builder, b, r, its, j, n, lines)) continue;
                            asLines = false;
                            int k = 0;
                            for (int c = 0; c < width; c++) {
                                if (!isSplit[c]) {
                                    BatchCopy.copyCell(builder, c, n, b.column(c), r, types[c], copy);
                                    continue;
                                }
                                builder.setFromText(c, n, item(its[k++], j));
                            }
                        }
                        items[r] = null;
                    }
                    return builder.build(n);
                }
            }

            /** Item {@code j} of a split column's items, as the row it gives holds it. */
            private String item(String[] parts, int j) {
                return several ? (j < parts.length ? parts[j] : empty) : parts[j].trim();
            }

            /**
             * Row {@code r} with item {@code j} of each split column, handed to the builder as one
             * line: of the batch's line where it keeps {@code lines}, otherwise of the text its
             * cells still hold. False, and nothing written, if a cell holds no text or the builder
             * takes no lines.
             */
            private boolean writeLine(RowModel.BatchBuilder builder, RecordBatch b, int r,
                                      String[][] its, int j, int n, boolean lines) {
                byte[] src = lines ? LineRows.block(b) : null;
                int at = 0;
                int from = lines ? LineRows.rowStart(b, r) : 0;
                int k = 0;
                for (int c = 0; c < width; c++) {
                    int to = lines ? LineRows.cellEnd(b, c, r) : 0;
                    if (c > 0) line = put(line, at++, (byte) '\t');
                    if (isSplit[c]) {
                        byte[] v = item(its[k++], j).getBytes(StandardCharsets.UTF_8);
                        line = room(line, at + v.length);
                        System.arraycopy(v, 0, line, at, v.length);
                        at += v.length;
                    } else if (lines) {
                        line = room(line, at + to - from);
                        System.arraycopy(src, from, line, at, to - from);
                        at += to - from;
                    } else {
                        ColumnVector v = b.column(c);
                        if (!v.isNull(r)) {
                            if (!v.holdsText()) return false;
                            int len = v.byteLength(r);
                            line = room(line, at + len);
                            v.copyBytes(r, line, at);
                            at += len;
                        }
                    }
                    ends[c] = at;
                    from = to + 1;
                }
                return builder.appendLine(n, line, 0, ends, 0);
            }

            /**
             * How many rows row {@code r} gives, its items left in {@link #items} when it is
             * split; null there when it goes on as it is.
             */
            private int itemsOf(RecordBatch b, int r) {
                items[r] = null;
                if (several) {
                    // Old gorpipe splits only a row whose text holds the separator as it is written.
                    boolean holds = false;
                    if (LineRows.has(b)) {
                        int from = LineRows.rowStart(b, r);
                        holds = indexOf(LineRows.block(b), from, LineRows.cellEnd(b, width - 1, r)) >= 0;
                    } else {
                        for (int c = 0; c < width && !holds; c++) holds = holds(b.column(c), r);
                    }
                    if (!holds) return 1;
                }
                String[][] its = new String[cols.length][];
                int most = 1;
                for (int k = 0; k < cols.length; k++) {
                    its[k] = pattern.split(text(b.column(cols[k]), r), -1);
                    most = Math.max(most, its[k].length);
                }
                // One column holding one item goes on untrimmed; several are rewritten as they are.
                if (!several && most == 1) return 1;
                items[r] = its;
                return most;
            }

            /** Whether the cell's text holds the separator as it is written. */
            private boolean holds(ColumnVector v, int r) {
                if (v.isNull(r)) return sepBytes.length == 0;
                if (!v.holdsText()) return v.getString(r).contains(separator);
                int len = v.byteLength(r);
                if (cell.length < len) cell = new byte[Integer.highestOneBit(Math.max(64, len)) * 2];
                v.copyBytes(r, cell, 0);
                return indexOf(cell, 0, len) >= 0;
            }

            /** Where the separator, as written, is first in {@code bytes[from, to)}, or -1. */
            private int indexOf(byte[] bytes, int from, int to) {
                outer:
                for (int i = from; i + sepBytes.length <= to; i++) {
                    for (int k = 0; k < sepBytes.length; k++) {
                        if (bytes[i + k] != sepBytes[k]) continue outer;
                    }
                    return i;
                }
                return -1;
            }
        };
    }

    private static byte[] room(byte[] a, int need) {
        return need <= a.length ? a : Arrays.copyOf(a, Math.max(a.length * 2, need));
    }

    private static byte[] put(byte[] a, int at, byte v) {
        a = room(a, at + 1);
        a[at] = v;
        return a;
    }

    /** A cell's text as old gorpipe reads it: an empty cell the empty string. */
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
        return "SplitExec";
    }
}
