package org.gorpipe.gornew.physical;

import org.gorpipe.gornew.api.BooleanColumn;
import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.DoubleColumn;
import org.gorpipe.gornew.api.ExecutionContext;
import org.gorpipe.gornew.api.IntColumn;
import org.gorpipe.gornew.api.NullBitmap;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.RowModel;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.api.StringColumn;
import org.gorpipe.gornew.logical.SortCol;
import org.gorpipe.gornew.sources.BlockText;

import java.io.BufferedOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.PriorityQueue;
import java.util.concurrent.atomic.AtomicLong;

public final class SortExec implements PhysicalPlan {
    /**
     * How much buffered data a whole-genome sort holds before spilling.
     *
     * This used to be a row count of 100,000, which ignores how wide a row is: the same count is
     * a few megabytes of narrow rows and fifty of wide ones. Worse, a sort of exactly that many
     * rows spilled to disk and back for data that fitted in memory several times over — measured
     * on the benchmark corpus, spilling cost 2.6 times the memory and 2.5 times the wall clock of
     * sorting the same rows in memory, and it was the whole of gornew's deficit against the old
     * engine on SORT.
     */
    private static final long DEFAULT_SPILL_BYTES = 256L * 1024 * 1024;

    /** Kept as a safety net for a pathological row count; the byte budget is what normally fires. */
    private static final int DEFAULT_SPILL_THRESHOLD = Integer.MAX_VALUE;
    /** Rows per output batch, as configured when this step was planned. */

    private final PhysicalPlan input;
    private final Schema schema;
    private final int spillThreshold;
    private final int window;
    private final int[] tieCols;
    private final boolean[] tieReverse;
    private final boolean[] tieNumeric;
    private final AtomicLong rowsOut = new AtomicLong();

    public SortExec(PhysicalPlan input, Schema schema) {
        this(input, schema, DEFAULT_SPILL_THRESHOLD);
    }

    public SortExec(PhysicalPlan input, Schema schema, int spillThreshold) {
        this(input, schema, spillThreshold, 0, List.of());
    }

    /**
     * @param window   sort window in base pairs, or 0 for a whole-genome sort. A windowed sort
     *                 streams: it holds rows back only until they are more than {@code window}
     *                 behind the newest position seen, and rejects input misordered by more than
     *                 that, the way old gorpipe's CheckOrder does.
     * @param sortCols tie-breakers applied only at equal (chrom, pos)
     */
    public SortExec(PhysicalPlan input, Schema schema, int spillThreshold, int window, List<SortCol> sortCols) {
        this.input = input;
        this.schema = schema;
        this.spillThreshold = spillThreshold;
        this.window = window;
        validateSortKey(schema);

        this.tieCols = new int[sortCols.size()];
        this.tieReverse = new boolean[sortCols.size()];
        this.tieNumeric = new boolean[sortCols.size()];
        for (int i = 0; i < sortCols.size(); i++) {
            SortCol c = sortCols.get(i);
            int idx = schema.indexOf(c.name());
            if (idx < 0) {
                throw new IllegalArgumentException("Unknown sort column '" + c.name() + "'; available: "
                        + schema.fields().stream().map(org.gorpipe.gornew.api.Field::name).toList());
            }
            tieCols[i] = idx;
            tieReverse[i] = c.reverse();
            tieNumeric[i] = c.numeric();
        }
    }

    /** Row count at which a whole-genome sort starts spilling to disk. */
    public static int defaultSpillThreshold() {
        return DEFAULT_SPILL_THRESHOLD;
    }

    /** Buffered bytes at which a whole-genome sort starts spilling to disk. */
    public static long defaultSpillBytes() {
        return DEFAULT_SPILL_BYTES;
    }

    private static void validateSortKey(Schema s) {
        if (s.size() < 2) throw new IllegalArgumentException("SORT requires at least (Chrom, Pos) columns");
        if (s.field(0).type() != DataType.STRING) {
            throw new IllegalArgumentException("SORT: column 0 must be STRING (Chrom), got " + s.field(0).type());
        }
        if (!s.field(1).type().isNumeric()) {
            throw new IllegalArgumentException("SORT: column 1 must be numeric (Pos), got " + s.field(1).type());
        }
    }

    @Override
    public Schema schema() {
        return schema;
    }

    @Override
    public CloseableBatchIterator execute(ExecutionContext ctx) {
        RowModel model = ctx.rowModel();
        if (window > 0) {
            return new WindowedIt(input.execute(ctx), sortComparator(), model, ctx.defaultBatchSize());
        }
        // Rows go into column arrays that grow by doubling, and sorting permutes an int[] of row
        // indexes. Buffering rows as Object[] instead costs an array per row and a box per numeric
        // cell before anything is even compared.
        RowBuffer buf = new RowBuffer(schema, Math.min(spillThreshold, 1 << 16));
        // An explicit row threshold is honoured as given — that is how the spill path is tested —
        // while the default sort spills on size instead.
        long spillBytes = spillThreshold == DEFAULT_SPILL_THRESHOLD ? DEFAULT_SPILL_BYTES : Long.MAX_VALUE;
        List<Spill> spills = new ArrayList<>();
        // Input that arrives in order is held as it is, its batches untouched, as old gorpipe
        // keeps rows it finds already sorted: if it is in order to the end, the batches go on as
        // they came. The first row out of order — or more than the sort would hold in memory —
        // and the held batches are copied into the buffer, and the sort goes on as ever.
        InOrder held = new InOrder(spillBytes);
        try (CloseableBatchIterator inner = input.execute(ctx)) {
            while (inner.hasNext()) {
                RecordBatch b = inner.next();
                if (held.active && held.take(b)) continue;
                if (held.active) {
                    held.active = false;
                    for (RecordBatch h : held.batches) {
                        try (h) {
                            buf.addAll(h);
                        }
                    }
                    held.batches.clear();
                }
                // The values are copied into the buffer, so the input batch is done with.
                try (b) {
                    buf.addAll(b);
                }
                if (buf.size() >= spillThreshold || buf.estimatedBytes() >= spillBytes) {
                    spills.add(spillToDisk(buf));
                    buf.clear();
                }
            }
        } catch (RuntimeException e) {
            held.closeAll();
            throw e;
        }
        if (held.active) return held.iterator();

        if (spills.isEmpty()) {
            return new BufferedIt(buf, sortedOrder(buf), model, ctx.defaultBatchSize());
        }
        if (buf.size() > 0) {
            spills.add(spillToDisk(buf));
            buf.clear();
        }
        return new KWayMergeIt(spills, model, ctx.defaultBatchSize());
    }

    /**
     * The same ordering over rows held as objects, for the windowed path.
     *
     * A windowed sort holds only as many rows as the window spans, so the array-per-row cost the
     * column buffer exists to remove is bounded there and converting it would buy nothing but
     * compaction bookkeeping. The two comparators must agree, which
     * {@code SortCompatTest.windowedAndGlobalSortAgree} checks on real data.
     */
    private Comparator<Object[]> sortComparator() {
        return (a, b) -> {
            int c = compareNullsFirst((String) a[0], (String) b[0]);
            if (c != 0) return c;
            Number pa = (Number) a[1];
            Number pb = (Number) b[1];
            if (pa == null || pb == null) {
                if (pa != pb) return pa == null ? -1 : 1;
            } else {
                c = Long.compare(pa.longValue(), pb.longValue());
                if (c != 0) return c;
            }
            if (tieCols.length == 0) {
                for (int i = 2; i < a.length && i < b.length; i++) {
                    int cmp = compareNullsFirst(text(a[i]), text(b[i]));
                    if (cmp != 0) return cmp;
                }
                return 0;
            }
            for (int i = 0; i < tieCols.length; i++) {
                int col = tieCols[i];
                int cmp = tieNumeric[i]
                        ? Double.compare(toDouble(a[col]), toDouble(b[col]))
                        : compareNullsFirst(text(a[col]), text(b[col]));
                if (cmp != 0) return tieReverse[i] ? -cmp : cmp;
            }
            return 0;
        };
    }

    private static String text(Object v) {
        return v == null ? "" : v.toString();
    }

    /**
     * A cell as the old engine's colAsDouble reads it for a numeric sort: an empty cell is NaN,
     * which {@link Double#compare} ranks above every number, so it goes last — as on the buffered
     * path ({@link #numericKey}). Non-numeric text sorts as 0.
     */
    private static double toDouble(Object v) {
        if (v == null) return Double.NaN;
        if (v instanceof Number n) return n.doubleValue();
        try {
            return Double.parseDouble(v.toString());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** The row indexes of {@code buf} in sorted order. */
    private int[] sortedOrder(RowBuffer buf) {
        int n = buf.size();
        int[] order = new int[n];
        for (int i = 0; i < n; i++) order[i] = i;
        IndexSort.sort(order, n, (a, b) -> compareRows(buf, a, buf, b));
        return order;
    }

    /**
     * Input batches held while every row has come in order, and the check that it has.
     *
     * Rows are compared on Chrom and Pos where they lie, as {@link #compareRows} does; two rows
     * level on both are copied into a two-row buffer and compared there by {@link #compareRows}
     * itself, so the check and the sort can never disagree about an order.
     */
    private final class InOrder {
        boolean active = true;
        final List<RecordBatch> batches = new ArrayList<>();
        private final long maxBytes;
        private long cells;
        private RecordBatch last;
        private int lastRow;
        private RowBuffer pair;

        InOrder(long maxBytes) {
            this.maxBytes = maxBytes;
        }

        /** Holds {@code b} if its rows follow the ones held so far in order; false if not. */
        boolean take(RecordBatch b) {
            int n = b.rowCount();
            if (n == 0) {
                b.close();
                return true;
            }
            // No more than the sort would hold in memory before spilling.
            if (rows() + n > spillThreshold || (cells + (long) n * schema.size()) * 16 >= maxBytes) return false;
            if (last != null && !inOrder(last, lastRow, b, 0)) return false;
            for (int r = 1; r < n; r++) {
                if (!inOrder(b, r - 1, b, r)) return false;
            }
            batches.add(b);
            cells += (long) n * schema.size();
            last = b;
            lastRow = n - 1;
            return true;
        }

        private long rows() {
            return schema.size() == 0 ? 0 : cells / schema.size();
        }

        /** Whether row {@code ra} of {@code a} may come before row {@code rb} of {@code b}. */
        private boolean inOrder(RecordBatch a, int ra, RecordBatch b, int rb) {
            ColumnVector ca = a.column(0);
            ColumnVector cb = b.column(0);
            boolean aNull = ca.isNull(ra);
            boolean bNull = cb.isNull(rb);
            if (aNull || bNull) {
                if (aNull != bNull) return aNull;
            } else {
                int c = ca.compareString(ra, cb, rb);
                if (c != 0) return c < 0;
            }
            ColumnVector pa = a.column(1);
            ColumnVector pb = b.column(1);
            boolean aPosNull = pa.isNull(ra);
            boolean bPosNull = pb.isNull(rb);
            if (aPosNull || bPosNull) {
                if (aPosNull != bPosNull) return aPosNull;
            } else {
                int c = Long.compare(pa.getLong(ra), pb.getLong(rb));
                if (c != 0) return c < 0;
            }
            // Level on both: what decides is the sort's own comparison of the whole rows.
            if (pair == null) pair = new RowBuffer(schema, 2);
            pair.clear();
            pair.addRow(a, ra);
            pair.addRow(b, rb);
            return compareRows(pair, 0, pair, 1) <= 0;
        }

        void closeAll() {
            for (RecordBatch h : batches) h.close();
            batches.clear();
        }

        /** The held batches, as they came. */
        CloseableBatchIterator iterator() {
            java.util.Iterator<RecordBatch> it = new ArrayList<>(batches).iterator();
            batches.clear();
            return new CloseableBatchIterator() {
                @Override
                public boolean hasNext() {
                    return it.hasNext();
                }

                @Override
                public RecordBatch next() {
                    RecordBatch b = it.next();
                    rowsOut.addAndGet(b.rowCount());
                    return b;
                }

                @Override
                public void close() {
                    while (it.hasNext()) it.next().close();
                }
            };
        }
    }

    /**
     * Orders on (Chrom, Pos), then on the {@code -c} tie-breakers, and failing those on the
     * remaining columns as text — the same key old gorpipe's Row.advancedCompare builds. A null
     * chromosome or position sorts first rather than throwing.
     *
     * Takes two buffers so the same ordering serves both the in-memory sort, where they are the
     * same buffer, and the spill merge, where each input has its own.
     */
    private int compareRows(RowBuffer a, int ra, RowBuffer b, int rb) {
        boolean aNull = a.isNull(0, ra);
        boolean bNull = b.isNull(0, rb);
        if (aNull || bNull) {
            if (aNull != bNull) return aNull ? -1 : 1;
        } else {
            int c = a.compareText(0, ra, b, rb);
            if (c != 0) return c;
        }

        boolean aPosNull = a.isNull(1, ra);
        boolean bPosNull = b.isNull(1, rb);
        if (aPosNull || bPosNull) {
            if (aPosNull != bPosNull) return aPosNull ? -1 : 1;
        } else {
            int c = Long.compare(a.positionOf(ra), b.positionOf(rb));
            if (c != 0) return c;
        }
        return compareTies(a, ra, b, rb);
    }

    private int compareTies(RowBuffer a, int ra, RowBuffer b, int rb) {
        if (tieCols.length == 0) return compareOtherCols(a, ra, b, rb);
        for (int i = 0; i < tieCols.length; i++) {
            int col = tieCols[i];
            int cmp;
            if (tieNumeric[i]) {
                cmp = Double.compare(numericKey(a, col, ra), numericKey(b, col, rb));
            } else {
                cmp = a.compareText(col, ra, b, rb);
            }
            if (cmp != 0) return tieReverse[i] ? -cmp : cmp;
        }
        return 0;
    }

    /**
     * A row's value for a numeric sort column, as the old engine reads it.
     *
     * The old SORT asks every numeric column for a double, and an empty cell parses to NaN — which
     * {@link Double#compare} ranks above every number, so empty cells go last, or first in a
     * reversed sort. Here only, not in RowBuffer#doubleOf, whose other callers read an empty
     * cell differently.
     */
    private static double numericKey(RowBuffer b, int col, int row) {
        return b.isNull(col, row) ? Double.NaN : b.doubleOf(col, row);
    }

    /** Default tie-break: everything after Chrom and Pos, compared as text. */
    private int compareOtherCols(RowBuffer a, int ra, RowBuffer b, int rb) {
        for (int c = 2; c < schema.size(); c++) {
            int cmp = a.compareText(c, ra, b, rb);
            if (cmp != 0) return cmp;
        }
        return 0;
    }

    private static int compareNullsFirst(String a, String b) {
        if (a == null || b == null) return a == b ? 0 : (a == null ? -1 : 1);
        return a.compareTo(b);
    }

    private void extractRows(RecordBatch b, List<Object[]> out) {
        int ncols = b.schema().size();
        int n = b.rowCount();
        for (int r = 0; r < n; r++) {
            Object[] row = new Object[ncols];
            for (int c = 0; c < ncols; c++) {
                ColumnVector v = b.column(c);
                if (v.isNull(r)) continue;
                // A number still held as the text it was read as keeps that text: it is what is
                // written out, and what a tie compares, as old gorpipe has it ("0.3010", not
                // "0.301"). Position stays a number, for the window.
                if (c >= 2 && v.holdsText()) {
                    row[c] = v.getString(r);
                    continue;
                }
                row[c] = switch (b.schema().field(c).type()) {
                    case STRING -> v.getString(r);
                    case INT -> v.getInt(r);
                    case LONG -> v.getLong(r);
                    case DOUBLE -> v.getDouble(r);
                    case BOOLEAN -> v.getBoolean(r);
                };
            }
            out.add(row);
        }
    }

    /** Bytes buffered on the way to and from a spill file. */
    private static final int SPILL_IO_BYTES = 1 << 20;

    /** A spilled run: its file, and whether any cell in it had to be written escaped. */
    private record Spill(Path path, boolean escaped) {}

    /**
     * Sorts the buffer and writes it out, a row a line, each cell as the query would write it.
     *
     * A row is the line it is written as, so reading the run back is reading text, and a row
     * goes on to the merge's output as the line it is. An empty cell is null. The few values a
     * line cannot hold as they are — a tab, a newline, a carriage return or a backslash in them,
     * or text that is there but empty — are escaped, and the run marked as having escapes.
     */
    private Spill spillToDisk(RowBuffer buf) {
        int[] order = sortedOrder(buf);
        int ncols = schema.size();
        try {
            Path p = Files.createTempFile("gornew-sort-", ".tsv");
            p.toFile().deleteOnExit();
            boolean escaped = false;
            // Rows in sorted order lie all over the buffer, which holds each column apart. Read a
            // row at a time, every cell is a miss in a different column; read a column at a time
            // for a chunk of rows, each column's cells come from one array, small enough to stay
            // in cache. The chunk's cells are then laid out as lines.
            // The longer the chunk, the more of a column's cache lines one read brings in serve
            // other rows of it; the chunk is held twice over, as columns and as lines.
            long rowBytes = Math.max(1, buf.estimatedBytes() / Math.max(1, order.length)) + 4L * ncols;
            int chunk = (int) Math.max(4096, Math.min(order.length, SPILL_CHUNK_BYTES / rowBytes));
            SpillLine[] cols = new SpillLine[ncols];
            int[][] cellEnds = new int[ncols][chunk];
            for (int c = 0; c < ncols; c++) cols[c] = new SpillLine();
            SpillLine lines = new SpillLine();
            try (OutputStream out = new BufferedOutputStream(Files.newOutputStream(p), SPILL_IO_BYTES)) {
                for (int base = 0; base < order.length; base += chunk) {
                    int m = Math.min(chunk, order.length - base);
                    for (int c = 0; c < ncols; c++) {
                        SpillLine col = cols[c];
                        col.length = 0;
                        int[] ends = cellEnds[c];
                        for (int i = 0; i < m; i++) {
                            escaped |= col.cell(buf, c, order[base + i]);
                            ends[i] = col.length;
                        }
                    }
                    lines.length = 0;
                    for (int i = 0; i < m; i++) {
                        for (int c = 0; c < ncols; c++) {
                            if (c > 0) lines.put((byte) '\t');
                            int from = i == 0 ? 0 : cellEnds[c][i - 1];
                            lines.put(cols[c].bytes, from, cellEnds[c][i]);
                        }
                        lines.put((byte) '\n');
                    }
                    out.write(lines.bytes, 0, lines.length);
                }
            }
            return new Spill(p, escaped);
        } catch (IOException e) {
            throw new RuntimeException("Failed to spill sort buffer", e);
        }
    }

    /** About how much of a spill is laid out together, a column at a time. */
    private static final long SPILL_CHUNK_BYTES = 64L * 1024 * 1024;

    /** One spill line being written. */
    private static final class SpillLine {
        byte[] bytes = new byte[1024];
        int length;
        private byte[] encoded = new byte[256];

        void put(byte b) {
            ensure(1);
            bytes[length++] = b;
        }

        void put(byte[] src, int from, int to) {
            ensure(to - from);
            System.arraycopy(src, from, bytes, length, to - from);
            length += to - from;
        }

        private void ensure(int more) {
            if (length + more > bytes.length) {
                bytes = java.util.Arrays.copyOf(bytes, Math.max(bytes.length * 2, length + more));
            }
        }

        /** Writes the cell; whether it had to be escaped. */
        boolean cell(RowBuffer buf, int c, int row) {
            if (buf.isNull(c, row)) return false;
            if (buf.holdsText(c)) return text(buf.textBytes(c), buf.textStart(c, row), buf.textEnd(c, row));
            switch (buf.type(c)) {
                case STRING -> {
                    String v = buf.getString(c, row);
                    if (v == null) return false;
                    int max = org.gorpipe.gornew.api.Utf8Bytes.maxEncodedLength(v.length());
                    if (encoded.length < max) encoded = new byte[max];
                    int n = org.gorpipe.gornew.api.Utf8Bytes.encode(v, 0, v.length(), encoded, 0);
                    return text(encoded, 0, n);
                }
                case INT -> {
                    ensure(20);
                    length += org.gorpipe.gornew.api.Digits.write((long) buf.getInt(c, row), bytes, length);
                }
                case LONG -> {
                    ensure(20);
                    length += org.gorpipe.gornew.api.Digits.write(buf.getLong(c, row), bytes, length);
                }
                case DOUBLE -> {
                    ensure(32);
                    length += org.gorpipe.gornew.api.Digits.write(buf.getDouble(c, row), bytes, length);
                }
                case BOOLEAN -> {
                    byte[] t = (buf.getBoolean(c, row) ? "true" : "false").getBytes(StandardCharsets.US_ASCII);
                    ensure(t.length);
                    System.arraycopy(t, 0, bytes, length, t.length);
                    length += t.length;
                }
            }
            return false;
        }

        /** Text that is there: as it is, or escaped where a line cannot hold it as it is. */
        private boolean text(byte[] src, int from, int to) {
            if (from == to) {
                ensure(2);
                bytes[length++] = '\\';
                bytes[length++] = 'E';
                return true;
            }
            boolean plain = true;
            for (int i = from; i < to && plain; i++) {
                byte b = src[i];
                plain = b != '\\' && b != '\t' && b != '\n' && b != '\r';
            }
            if (plain) {
                ensure(to - from);
                System.arraycopy(src, from, bytes, length, to - from);
                length += to - from;
                return false;
            }
            ensure(2 * (to - from));
            for (int i = from; i < to; i++) {
                byte b = src[i];
                switch (b) {
                    case '\\' -> { bytes[length++] = '\\'; bytes[length++] = '\\'; }
                    case '\t' -> { bytes[length++] = '\\'; bytes[length++] = 't'; }
                    case '\n' -> { bytes[length++] = '\\'; bytes[length++] = 'n'; }
                    case '\r' -> { bytes[length++] = '\\'; bytes[length++] = 'r'; }
                    default -> bytes[length++] = b;
                }
            }
            return true;
        }
    }

    /**
     * Orders two spilled rows as {@link #compareRows} orders them in memory: they are the same
     * cells, written as the text the comparison of a cell as text reads.
     */
    private int compareSpilled(Cursor a, Cursor b) {
        int c = compareCells(a, 0, b, 0);
        if (c != 0) return c;
        boolean aPosNull = a.isNull(1);
        boolean bPosNull = b.isNull(1);
        if (aPosNull || bPosNull) {
            if (aPosNull != bPosNull) return aPosNull ? -1 : 1;
        } else {
            c = Long.compare(a.position(), b.position());
            if (c != 0) return c;
        }
        if (tieCols.length == 0) {
            for (int col = 2; col < schema.size(); col++) {
                c = compareCells(a, col, b, col);
                if (c != 0) return c;
            }
            return 0;
        }
        for (int i = 0; i < tieCols.length; i++) {
            int col = tieCols[i];
            int cmp = tieNumeric[i]
                    ? Double.compare(a.numericKey(col), b.numericKey(col))
                    : compareCells(a, col, b, col);
            if (cmp != 0) return tieReverse[i] ? -cmp : cmp;
        }
        return 0;
    }

    /** Two cells as text, byte by byte; null first. */
    private static int compareCells(Cursor a, int ca, Cursor b, int cb) {
        boolean an = a.isNull(ca);
        boolean bn = b.isNull(cb);
        if (an || bn) return an == bn ? 0 : (an ? -1 : 1);
        byte[] x = a.row;
        byte[] y = b.row;
        int xf = a.starts[ca];
        int xl = a.ends[ca] - xf;
        int yf = b.starts[cb];
        int yl = b.ends[cb] - yf;
        int len = Math.min(xl, yl);
        for (int k = 0; k < len; k++) {
            int d = (x[xf + k] & 0xff) - (y[yf + k] & 0xff);
            if (d != 0) return d;
        }
        return xl - yl;
    }

    /**
     * Builds a batch from buffered rows straight into the query's model. Assembling heap column
     * arrays first and wrapping them would copy the whole batch a second time under a model that
     * is not heap-backed.
     */
    private RecordBatch batchFrom(List<Object[]> rows, int offset, int n, RowModel model) {
        int ncols = schema.size();
        try (RowModel.BatchBuilder builder = model.newBuilder(schema, n)) {
            for (int c = 0; c < ncols; c++) {
                DataType type = schema.field(c).type();
                for (int i = 0; i < n; i++) {
                    BatchCopy.setValue(builder, c, i, rows.get(offset + i)[c], type);
                }
            }
            return builder.build(n);
        }
    }

    private final class WindowedIt implements CloseableBatchIterator {
        /** Rows per output batch: the query's batch size. */
        private final int batchRows;
        private final CloseableBatchIterator inner;
        private final Comparator<Object[]> cmp;
        /**
         * Rows waiting for the stream to move past them, smallest first. A row's arrival number
         * breaks ties, so equal rows leave in the order they came, as a stable sort has them.
         * Re-sorting a list of them at every row made a window as wide as a chromosome quadratic.
         */
        private final java.util.PriorityQueue<Waiting> buffer;
        private long arrivals;
        private final List<Object[]> ready = new ArrayList<>();
        private int readyOffset;
        private String currentChrom;
        private long maxPos = Long.MIN_VALUE;
        private long lastReleasedPos = Long.MIN_VALUE;
        private boolean innerDone;

        private final RowModel model;

        WindowedIt(CloseableBatchIterator inner, Comparator<Object[]> cmp, RowModel model, int batchRows) {
            this.batchRows = batchRows;
            this.inner = inner;
            this.cmp = cmp;
            this.model = model;
            this.buffer = new java.util.PriorityQueue<>((x, y) -> {
                int c = cmp.compare(x.row, y.row);
                return c != 0 ? c : java.lang.Long.compare(x.arrival, y.arrival);
            });
        }

        @Override
        public boolean hasNext() {
            fill();
            return readyOffset < ready.size();
        }

        @Override
        public RecordBatch next() {
            if (!hasNext()) throw new NoSuchElementException();
            int n = Math.min(batchRows, ready.size() - readyOffset);
            RecordBatch b = batchFrom(ready, readyOffset, n, model);
            readyOffset += n;
            rowsOut.addAndGet(n);
            return b;
        }

        private void fill() {
            while (readyOffset >= ready.size() && !innerDone) {
                ready.clear();
                readyOffset = 0;
                if (!inner.hasNext()) {
                    innerDone = true;
                    release(buffer.size());
                    break;
                }
                List<Object[]> rows = new ArrayList<>();
                // extractRows copies the values out, so the input batch is done with.
                try (RecordBatch in = inner.next()) {
                    extractRows(in, rows);
                }
                // Admit rows one at a time: the window check and the release cutoff both depend on
                // how far the stream has advanced, so batching them would let a row slip past the
                // window unnoticed just because it shared a batch with the row that overtook it.
                for (Object[] row : rows) {
                    admit(row);
                }
            }
        }

        private void admit(Object[] row) {
            String chrom = (String) row[0];
            if (currentChrom != null && !currentChrom.equals(chrom)) {
                if (chrom != null && chrom.compareTo(currentChrom) < 0) {
                    throw new IllegalStateException("SORT: chromosomes are out of order — "
                            + chrom + " arrived after " + currentChrom);
                }
                // New chromosome: nothing buffered can be overtaken any more.
                release(buffer.size());
                maxPos = Long.MIN_VALUE;
                lastReleasedPos = Long.MIN_VALUE;
            }
            currentChrom = chrom;

            Number pos = (Number) row[1];
            long p = pos == null ? Long.MIN_VALUE : pos.longValue();
            if (lastReleasedPos != Long.MIN_VALUE && p < lastReleasedPos) {
                throw new IllegalStateException(
                        "SORT: input is out of order by more than the sort window of " + window
                                + " — " + chrom + ":" + p + " arrived after " + chrom + ":"
                                + lastReleasedPos + " was already released");
            }
            if (pos != null) maxPos = Math.max(maxPos, p);
            buffer.add(new Waiting(row, arrivals++));
            releaseSettled();
        }

        /**
         * Releases, smallest first, every buffered row that can no longer be overtaken by later
         * input: up to the first that is still within the window of the furthest position seen.
         */
        private void releaseSettled() {
            if (buffer.isEmpty() || maxPos == Long.MIN_VALUE) return;
            long cutoff = maxPos - window;
            while (!buffer.isEmpty()) {
                Number pos = (Number) buffer.peek().row[1];
                if (pos != null && pos.longValue() > cutoff) break;
                releaseOne();
            }
        }

        /** Releases {@code count} rows, smallest first. */
        private void release(int count) {
            for (int i = 0; i < count && !buffer.isEmpty(); i++) releaseOne();
        }

        private void releaseOne() {
            Object[] row = buffer.poll().row;
            Number pos = (Number) row[1];
            if (pos != null) lastReleasedPos = pos.longValue();
            ready.add(row);
        }

        @Override
        public void close() {
            inner.close();
        }
    }

    /** A row in a windowed sort's buffer, with when it arrived. */
    private record Waiting(Object[] row, long arrival) {}

    /** Emits the buffered rows in sorted order, walking the permutation rather than moving rows. */
    private final class BufferedIt implements CloseableBatchIterator {
        /** Rows per output batch: the query's batch size. */
        private final int batchRows;
        private final RowBuffer buf;
        private final int[] order;
        private final RowModel model;
        private int offset;

        BufferedIt(RowBuffer buf, int[] order, RowModel model, int batchRows) {
            this.batchRows = batchRows;
            this.buf = buf;
            this.order = order;
            this.model = model;
        }

        @Override
        public boolean hasNext() {
            return offset < order.length;
        }

        @Override
        public RecordBatch next() {
            if (!hasNext()) throw new NoSuchElementException();
            int n = Math.min(batchRows, order.length - offset);
            try (RowModel.BatchBuilder builder = model.newBuilder(schema, n)) {
                for (int i = 0; i < n; i++) {
                    buf.writeRow(builder, order[offset + i], i);
                }
                RecordBatch b = builder.build(n);
                offset += n;
                rowsOut.addAndGet(n);
                return b;
            }
        }

        @Override
        public void close() {}
    }

    private final class KWayMergeIt implements CloseableBatchIterator {
        /** Rows per output batch: the query's batch size. */
        private final int batchRows;
        private final List<Spill> spills;
        private final List<InputStream> inputs = new ArrayList<>();
        private final PriorityQueue<Cursor> heap;
        private boolean exhausted = false;

        private final RowModel model;

        KWayMergeIt(List<Spill> spills, RowModel model, int batchRows) {
            this.batchRows = batchRows;
            this.model = model;
            this.spills = spills;
            // A PriorityQueue is not stable, so break ties on the spill index. Spills are written
            // in input order and each is sorted stably, which makes the merge stable overall —
            // otherwise equal keys came out in a different order than the in-memory path.
            this.heap = new PriorityQueue<>((a, b) -> {
                int c = compareSpilled(a, b);
                return c != 0 ? c : Integer.compare(a.source, b.source);
            });
            try {
                for (int i = 0; i < spills.size(); i++) {
                    InputStream in = Files.newInputStream(spills.get(i).path());
                    inputs.add(in);
                    Cursor cur = new Cursor(i, in, spills.get(i).escaped());
                    if (cur.advance()) heap.add(cur);
                }
            } catch (IOException | RuntimeException e) {
                cleanup();
                throw new RuntimeException("Failed to open spill files", e);
            }
        }

        @Override
        public boolean hasNext() {
            return !exhausted && !heap.isEmpty();
        }

        @Override
        public RecordBatch next() {
            if (!hasNext()) throw new NoSuchElementException();
            // Each polled row goes into the builder as the line it was spilled as, or a cell at a
            // time where it had escapes or the model takes no lines.
            try (RowModel.BatchBuilder builder = model.newBuilder(schema, batchRows)) {
                int n = 0;
                while (!heap.isEmpty() && n < batchRows) {
                    Cursor cur = heap.poll();
                    cur.writeTo(builder, n);
                    n++;
                    if (cur.advance()) heap.add(cur);
                }
                if (heap.isEmpty() && n == 0) exhausted = true;
                RecordBatch b = builder.build(n);
                rowsOut.addAndGet(n);
                return b;
            }
        }

        @Override
        public void close() {
            cleanup();
        }

        private void cleanup() {
            for (InputStream in : inputs) {
                try { in.close(); } catch (IOException ignored) {}
            }
            for (Spill s : spills) {
                try { Files.deleteIfExists(s.path()); } catch (IOException ignored) {}
            }
        }
    }

    /**
     * One spill file's read head: the current row, as the cells of a line in the reader's buffer,
     * or — for a line with escapes — undone into a scratch buffer of its own. A row's bytes stay
     * where they are until the next is read.
     */
    private final class Cursor {
        final int source;
        private final BlockText.ByteLines lines;
        private final boolean escapedFile;
        private final int ncols = schema.size();
        final int[] starts = new int[ncols];
        final int[] ends = new int[ncols];
        /** The bytes the current row's cells lie in. */
        byte[] row;
        /** Where the current row's line starts in {@link #row}, when it is a line as it stands. */
        private int lineFrom;
        /** Whether the current row is a line as it stands, every empty cell null. */
        private boolean whole;
        /** For a row with escapes: which empty cells hold empty text rather than null. */
        private final boolean[] emptyText = new boolean[ncols];
        private byte[] scratch = new byte[256];

        Cursor(int source, InputStream in, boolean escapedFile) {
            this.source = source;
            this.lines = new BlockText.ByteLines(in, SPILL_IO_BYTES);
            this.escapedFile = escapedFile;
        }

        boolean advance() {
            int len = lines.next();
            if (len < 0) return false;
            byte[] b = lines.buffer();
            int off = lines.offset();
            int found = BlockText.splitOffsets(b, off, len, ncols, starts, ends);
            if (found != ncols) {
                throw new IllegalStateException("Spill row of " + found + " cells, not " + ncols);
            }
            row = b;
            lineFrom = off;
            whole = true;
            if (escapedFile) {
                for (int i = off; i < off + len; i++) {
                    if (b[i] == '\\') {
                        unescape(b, len);
                        break;
                    }
                }
            }
            return true;
        }

        /** Undoes the escapes of the current line into the scratch buffer. */
        private void unescape(byte[] b, int len) {
            whole = false;
            if (scratch.length < len) scratch = new byte[Math.max(len, scratch.length * 2)];
            int p = 0;
            for (int c = 0; c < ncols; c++) {
                int s = starts[c];
                int e = ends[c];
                int from = p;
                emptyText[c] = e - s == 2 && b[s] == '\\' && b[s + 1] == 'E';
                if (!emptyText[c]) {
                    for (int i = s; i < e; i++) {
                        byte x = b[i];
                        if (x == '\\' && i + 1 < e) {
                            byte y = b[++i];
                            x = switch (y) {
                                case 't' -> (byte) '\t';
                                case 'n' -> (byte) '\n';
                                case 'r' -> (byte) '\r';
                                default -> y;
                            };
                        }
                        scratch[p++] = x;
                    }
                }
                starts[c] = from;
                ends[c] = p;
            }
            row = scratch;
        }

        boolean isNull(int c) {
            return starts[c] == ends[c] && (whole || !emptyText[c]);
        }

        long position() {
            return RowBuffer.parseLong(row, starts[1], ends[1]);
        }

        /** The cell as a numeric sort reads it: NaN when empty, 0 when not a number. */
        double numericKey(int c) {
            if (isNull(c)) return Double.NaN;
            try {
                return Double.parseDouble(new String(row, starts[c], ends[c] - starts[c], StandardCharsets.UTF_8));
            } catch (NumberFormatException notANumber) {
                return 0;
            }
        }

        void writeTo(RowModel.BatchBuilder builder, int dstRow) {
            if (whole && builder.appendLine(dstRow, row, lineFrom, ends, 0)) return;
            for (int c = 0; c < ncols; c++) {
                if (isNull(c)) builder.setNull(c, dstRow);
                else if (starts[c] == ends[c]) builder.setString(c, dstRow, "");
                else builder.setFromText(c, dstRow, row, starts[c], ends[c]);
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
        return "SortExec(threshold=" + spillThreshold + ")";
    }

    // Used by tests to dedupe empty return paths; not part of public API.
    @SuppressWarnings("unused")
    static List<Object[]> emptyBuffer() {
        return Collections.emptyList();
    }
}
