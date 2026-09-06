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
    private static final int DEFAULT_SPILL_THRESHOLD = 100_000;
    private static final int OUT_BATCH_SIZE = 1024;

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
            return new WindowedIt(input.execute(ctx), sortComparator(), model);
        }
        List<Object[]> buf = new ArrayList<>();
        List<Path> spills = new ArrayList<>();
        Comparator<Object[]> cmp = sortComparator();
        try (CloseableBatchIterator inner = input.execute(ctx)) {
            while (inner.hasNext()) {
                // extractRows copies the values out, so the input batch is done with.
                try (RecordBatch b = inner.next()) {
                    extractRows(b, buf);
                }
                if (buf.size() >= spillThreshold) {
                    buf.sort(cmp);
                    spills.add(spillToDisk(buf));
                    buf.clear();
                }
            }
        }

        if (spills.isEmpty()) {
            buf.sort(cmp);
            return new BufferedIt(buf, model);
        }
        if (!buf.isEmpty()) {
            buf.sort(cmp);
            spills.add(spillToDisk(buf));
            buf.clear();
        }
        return new KWayMergeIt(spills, cmp, model);
    }

    /**
     * Orders on (Chrom, Pos), then on the {@code -c} tie-breakers, and failing those on the
     * remaining columns as text — the same key old gorpipe's Row.advancedCompare builds. A null
     * key sorts first rather than throwing.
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
            return compareTies(a, b);
        };
    }

    private int compareTies(Object[] a, Object[] b) {
        if (tieCols.length == 0) return compareOtherCols(a, b);
        for (int i = 0; i < tieCols.length; i++) {
            int col = tieCols[i];
            int cmp;
            if (tieNumeric[i]) {
                cmp = Double.compare(toDouble(a[col]), toDouble(b[col]));
            } else {
                cmp = compareNullsFirst(text(a[col]), text(b[col]));
            }
            if (cmp != 0) return tieReverse[i] ? -cmp : cmp;
        }
        return 0;
    }

    /** Default tie-break: everything after Chrom and Pos, joined by tabs, compared as text. */
    private int compareOtherCols(Object[] a, Object[] b) {
        for (int c = 2; c < a.length && c < b.length; c++) {
            int cmp = compareNullsFirst(text(a[c]), text(b[c]));
            if (cmp != 0) return cmp;
        }
        return 0;
    }

    private static String text(Object v) {
        return v == null ? "" : v.toString();
    }

    /** Non-numeric text sorts as 0, matching colAsDouble's behaviour in the old engine. */
    private static double toDouble(Object v) {
        if (v == null) return 0;
        if (v instanceof Number n) return n.doubleValue();
        try {
            return Double.parseDouble(v.toString());
        } catch (NumberFormatException e) {
            return 0;
        }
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

    private Path spillToDisk(List<Object[]> rows) {
        try {
            Path p = Files.createTempFile("gornew-sort-", ".tsv");
            try (BufferedWriter w = Files.newBufferedWriter(p, StandardCharsets.UTF_8)) {
                StringBuilder sb = new StringBuilder();
                for (Object[] row : rows) {
                    sb.setLength(0);
                    for (int c = 0; c < row.length; c++) {
                        if (c > 0) sb.append('\t');
                        escapeInto(row[c], sb);
                    }
                    sb.append('\n');
                    w.write(sb.toString());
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
    private static void escapeInto(Object value, StringBuilder sb) {
        if (value == null) {
            sb.append("\\N");
            return;
        }
        String s = value.toString();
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

    private Object[] parseRow(String line) {
        int ncols = schema.size();
        Object[] row = new Object[ncols];
        int from = 0;
        int len = line.length();
        for (int c = 0; c < ncols; c++) {
            if (from > len) continue;
            int to = line.indexOf('\t', from);
            if (to < 0) to = len;
            String text = from >= to ? "" : line.substring(from, to);
            from = to + 1;
            if (text.equals("\\N")) continue; // null
            text = unescape(text);
            row[c] = switch (schema.field(c).type()) {
                case STRING -> text;
                case INT -> text.isEmpty() ? null : Integer.parseInt(text);
                case LONG -> text.isEmpty() ? null : Long.parseLong(text);
                case DOUBLE -> text.isEmpty() ? null : Double.parseDouble(text);
                case BOOLEAN -> text.isEmpty() ? null : Boolean.parseBoolean(text);
            };
        }
        return row;
    }

    private RecordBatch batchFrom(List<Object[]> rows, int offset, int n, RowModel model) {
        int ncols = schema.size();
        Object[] builders = new Object[ncols];
        NullBitmap[] nulls = new NullBitmap[ncols];
        for (int c = 0; c < ncols; c++) {
            nulls[c] = new NullBitmap(n);
            builders[c] = switch (schema.field(c).type()) {
                case STRING -> new String[n];
                case INT -> new int[n];
                case LONG, DOUBLE -> new double[n];
                case BOOLEAN -> new boolean[n];
            };
        }
        for (int i = 0; i < n; i++) {
            Object[] row = rows.get(offset + i);
            for (int c = 0; c < ncols; c++) {
                if (row[c] == null) {
                    nulls[c].setNull(i);
                    continue;
                }
                switch (schema.field(c).type()) {
                    case STRING -> ((String[]) builders[c])[i] = (String) row[c];
                    case INT -> ((int[]) builders[c])[i] = (Integer) row[c];
                    case LONG, DOUBLE -> ((double[]) builders[c])[i] = ((Number) row[c]).doubleValue();
                    case BOOLEAN -> ((boolean[]) builders[c])[i] = (Boolean) row[c];
                }
            }
        }
        List<ColumnVector> cols = new ArrayList<>(ncols);
        for (int c = 0; c < ncols; c++) {
            cols.add(switch (schema.field(c).type()) {
                case STRING -> new StringColumn((String[]) builders[c], nulls[c]);
                case INT -> new IntColumn((int[]) builders[c], nulls[c]);
                case LONG, DOUBLE -> new DoubleColumn((double[]) builders[c], nulls[c]);
                case BOOLEAN -> new BooleanColumn((boolean[]) builders[c], nulls[c]);
            });
        }
        return model.wrap(schema, cols, n);
    }

    /**
     * Streaming windowed sort. Rows are buffered while they could still be overtaken — that is,
     * while their position is within {@code window} of the newest position seen on the same
     * chromosome — and released in sorted order once they cannot be. A chromosome change flushes
     * everything held. A row that arrives already older than what has been released means the
     * input was misordered by more than the window, which old gorpipe rejects through CheckOrder.
     */
    private final class WindowedIt implements CloseableBatchIterator {
        private final CloseableBatchIterator inner;
        private final Comparator<Object[]> cmp;
        private final List<Object[]> buffer = new ArrayList<>();
        private final List<Object[]> ready = new ArrayList<>();
        private int readyOffset;
        private String currentChrom;
        private long maxPos = Long.MIN_VALUE;
        private long lastReleasedPos = Long.MIN_VALUE;
        private boolean innerDone;

        private final RowModel model;

        WindowedIt(CloseableBatchIterator inner, Comparator<Object[]> cmp, RowModel model) {
            this.inner = inner;
            this.cmp = cmp;
            this.model = model;
        }

        @Override
        public boolean hasNext() {
            fill();
            return readyOffset < ready.size();
        }

        @Override
        public RecordBatch next() {
            if (!hasNext()) throw new NoSuchElementException();
            int n = Math.min(OUT_BATCH_SIZE, ready.size() - readyOffset);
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
            buffer.add(row);
            releaseSettled();
        }

        /** Releases every buffered row that can no longer be overtaken by later input. */
        private void releaseSettled() {
            if (buffer.isEmpty() || maxPos == Long.MIN_VALUE) return;
            long cutoff = maxPos - window;
            buffer.sort(cmp);
            int settled = 0;
            while (settled < buffer.size()) {
                Number pos = (Number) buffer.get(settled)[1];
                if (pos != null && pos.longValue() > cutoff) break;
                settled++;
            }
            release(settled);
        }

        private void release(int count) {
            if (count <= 0) return;
            List<Object[]> head = buffer.subList(0, count);
            head.sort(cmp);
            for (Object[] row : head) {
                Number pos = (Number) row[1];
                if (pos != null) lastReleasedPos = pos.longValue();
                ready.add(row);
            }
            head.clear();
        }

        @Override
        public void close() {
            inner.close();
        }
    }

    private final class BufferedIt implements CloseableBatchIterator {
        private final List<Object[]> rows;
        private final RowModel model;
        private int offset;

        BufferedIt(List<Object[]> rows, RowModel model) {
            this.rows = rows;
            this.model = model;
        }

        @Override
        public boolean hasNext() {
            return offset < rows.size();
        }

        @Override
        public RecordBatch next() {
            if (!hasNext()) throw new NoSuchElementException();
            int n = Math.min(OUT_BATCH_SIZE, rows.size() - offset);
            RecordBatch b = batchFrom(rows, offset, n, model);
            offset += n;
            rowsOut.addAndGet(n);
            return b;
        }

        @Override
        public void close() {}
    }

    private final class KWayMergeIt implements CloseableBatchIterator {
        private final List<Path> spills;
        private final List<BufferedReader> readers = new ArrayList<>();
        private final PriorityQueue<Cursor> heap;
        private boolean exhausted = false;

        private final RowModel model;

        KWayMergeIt(List<Path> spills, Comparator<Object[]> cmp, RowModel model) {
            this.model = model;
            this.spills = spills;
            // A PriorityQueue is not stable, so break ties on the spill index. Spills are written
            // in input order and each is sorted stably, which makes the merge stable overall —
            // otherwise equal keys came out in a different order than the in-memory path.
            this.heap = new PriorityQueue<>((a, b) -> {
                int c = cmp.compare(a.row, b.row);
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
            List<Object[]> pulled = new ArrayList<>(OUT_BATCH_SIZE);
            while (!heap.isEmpty() && pulled.size() < OUT_BATCH_SIZE) {
                Cursor cur = heap.poll();
                pulled.add(cur.row);
                if (cur.advance()) heap.add(cur);
            }
            if (heap.isEmpty()) exhausted = pulled.isEmpty() || exhausted;
            RecordBatch b = batchFrom(pulled, 0, pulled.size(), model);
            rowsOut.addAndGet(b.rowCount());
            return b;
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

        private final class Cursor {
            final int source;
            final BufferedReader reader;
            Object[] row;

            Cursor(int source, BufferedReader reader) {
                this.source = source;
                this.reader = reader;
            }

            boolean advance() {
                try {
                    String line = reader.readLine();
                    if (line == null) {
                        row = null;
                        return false;
                    }
                    row = parseRow(line);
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
