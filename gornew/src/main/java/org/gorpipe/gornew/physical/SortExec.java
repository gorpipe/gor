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

import java.io.BufferedReader;
import java.io.BufferedWriter;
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
        List<Path> spills = new ArrayList<>();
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

    /** Sorts the buffer and writes it out, one escaped line per row. */
    private Path spillToDisk(RowBuffer buf) {
        int[] order = sortedOrder(buf);
        try {
            Path p = Files.createTempFile("gornew-sort-", ".tsv");
            try (BufferedWriter w = Files.newBufferedWriter(p, StandardCharsets.UTF_8)) {
                StringBuilder sb = new StringBuilder();
                int ncols = schema.size();
                for (int i = 0; i < order.length; i++) {
                    int row = order[i];
                    sb.setLength(0);
                    for (int c = 0; c < ncols; c++) {
                        if (c > 0) sb.append('\t');
                        escapeInto(buf, c, row, sb);
                    }
                    sb.append('\n');
                    w.append(sb);
                }
            }
            p.toFile().deleteOnExit();
            return p;
        } catch (IOException e) {
            throw new RuntimeException("Failed to spill sort buffer", e);
        }
    }

    /**
     * Escapes one spilled value. A spill row is one line of tab-separated fields, so a value
     * holding a tab, a newline or a backslash has to be encoded or it shifts every column after it
     * on read-back. Null is written as {@code \N}, which an escaped literal backslash can never
     * produce, so null stays distinguishable from the empty string.
     */
    private static void escapeInto(RowBuffer buf, int col, int row, StringBuilder sb) {
        if (buf.isNull(col, row)) {
            sb.append("\\N");
            return;
        }
        String s = buf.textOf(col, row);
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            switch (ch) {
                case '\\' -> sb.append("\\\\");
                case '\t' -> sb.append("\\t");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                default -> sb.append(ch);
            }
        }
    }

    /** True when the field is the two-character null marker. */
    private static boolean isNullMarker(String line, int from, int to) {
        return to - from == 2 && line.charAt(from) == '\\' && line.charAt(from + 1) == 'N';
    }

    private static boolean hasBackslash(String line, int from, int to) {
        for (int i = from; i < to; i++) {
            if (line.charAt(i) == '\\') return true;
        }
        return false;
    }

    private static String unescape(String text) {
        if (text.indexOf('\\') < 0) return text;
        StringBuilder sb = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch != '\\' || i + 1 >= text.length()) {
                sb.append(ch);
                continue;
            }
            char next = text.charAt(++i);
            switch (next) {
                case '\\' -> sb.append('\\');
                case 't' -> sb.append('\t');
                case 'n' -> sb.append('\n');
                case 'r' -> sb.append('\r');
                default -> sb.append('\\').append(next);
            }
        }
        return sb.toString();
    }

    /** Reads one spilled line into {@code row} of {@code buf}, undoing the escaping. */
    private void parseInto(RowBuffer buf, int row, String line) {
        int ncols = schema.size();
        int from = 0;
        int len = line.length();
        for (int c = 0; c < ncols; c++) {
            buf.clearNull(c, row);
            if (from > len) {
                buf.setNull(c, row);
                continue;
            }
            int to = line.indexOf('\t', from);
            if (to < 0) to = len;
            int start = from;
            from = to + 1;

            if (start >= to) {
                // Empty field: null for a number, the empty string for text.
                if (schema.field(c).type() == DataType.STRING) buf.setString(c, row, "");
                else buf.setNull(c, row);
                continue;
            }
            if (isNullMarker(line, start, to)) {
                buf.setNull(c, row);
                continue;
            }

            // Most fields carry no escape, so they can be parsed where they lie. Only a field
            // that actually contains a backslash has to be materialized and unescaped.
            boolean escaped = hasBackslash(line, start, to);
            switch (schema.field(c).type()) {
                case STRING -> buf.setString(c, row,
                        escaped ? unescape(line.substring(start, to)) : line.substring(start, to));
                case INT -> buf.setInt(c, row, escaped
                        ? Integer.parseInt(unescape(line.substring(start, to)))
                        : Integer.parseInt(line, start, to, 10));
                case LONG -> buf.setLong(c, row, escaped
                        ? Long.parseLong(unescape(line.substring(start, to)))
                        : Long.parseLong(line, start, to, 10));
                case DOUBLE -> buf.setDouble(c, row, Double.parseDouble(
                        escaped ? unescape(line.substring(start, to)) : line.substring(start, to)));
                case BOOLEAN -> buf.setBoolean(c, row,
                        Boolean.parseBoolean(line.substring(start, to)));
            }
        }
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
        private final List<Path> spills;
        private final List<BufferedReader> readers = new ArrayList<>();
        private final PriorityQueue<Cursor> heap;
        private boolean exhausted = false;

        private final RowModel model;

        KWayMergeIt(List<Path> spills, RowModel model, int batchRows) {
            this.batchRows = batchRows;
            this.model = model;
            this.spills = spills;
            // A PriorityQueue is not stable, so break ties on the spill index. Spills are written
            // in input order and each is sorted stably, which makes the merge stable overall —
            // otherwise equal keys came out in a different order than the in-memory path.
            this.heap = new PriorityQueue<>((a, b) -> {
                int c = compareRows(a.buf, 0, b.buf, 0);
                return c != 0 ? c : Integer.compare(a.source, b.source);
            });
            try {
                for (int i = 0; i < spills.size(); i++) {
                    BufferedReader r = Files.newBufferedReader(spills.get(i), StandardCharsets.UTF_8);
                    readers.add(r);
                    Cursor cur = new Cursor(i, r);
                    if (cur.advance()) heap.add(cur);
                }
            } catch (IOException e) {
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
            // Each polled row is written straight into the builder. Collecting them first would
            // put every row back into an object, which is what this path exists to avoid.
            try (RowModel.BatchBuilder builder = model.newBuilder(schema, batchRows)) {
                int n = 0;
                while (!heap.isEmpty() && n < batchRows) {
                    Cursor cur = heap.poll();
                    cur.buf.writeRow(builder, 0, n);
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
            for (BufferedReader r : readers) {
                try { r.close(); } catch (IOException ignored) {}
            }
            for (Path p : spills) {
                try { Files.deleteIfExists(p); } catch (IOException ignored) {}
            }
        }

        /**
         * One spill file's read head. It holds a single-row buffer that is overwritten in place on
         * every advance, so the merge allocates per spill file rather than per row.
         */
        private final class Cursor {
            final int source;
            final BufferedReader reader;
            final RowBuffer buf = new RowBuffer(schema, 1);

            Cursor(int source, BufferedReader reader) {
                this.source = source;
                this.reader = reader;
                buf.addRow();
            }

            boolean advance() {
                try {
                    String line = reader.readLine();
                    if (line == null) return false;
                    parseInto(buf, 0, line);
                    return true;
                } catch (IOException e) {
                    throw new RuntimeException("Failed to read spill source " + source, e);
                }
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
