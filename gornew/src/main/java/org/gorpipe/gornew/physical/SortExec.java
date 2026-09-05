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
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.api.StringColumn;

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
    private final AtomicLong rowsOut = new AtomicLong();

    public SortExec(PhysicalPlan input, Schema schema) {
        this(input, schema, DEFAULT_SPILL_THRESHOLD);
    }

    public SortExec(PhysicalPlan input, Schema schema, int spillThreshold) {
        this.input = input;
        this.schema = schema;
        this.spillThreshold = spillThreshold;
        validateSortKey(schema);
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
        List<Object[]> buf = new ArrayList<>();
        List<Path> spills = new ArrayList<>();
        Comparator<Object[]> cmp = sortComparator();
        try (CloseableBatchIterator inner = input.execute(ctx)) {
            while (inner.hasNext()) {
                RecordBatch b = inner.next();
                extractRows(b, buf);
                if (buf.size() >= spillThreshold) {
                    buf.sort(cmp);
                    spills.add(spillToDisk(buf));
                    buf.clear();
                }
            }
        }

        if (spills.isEmpty()) {
            buf.sort(cmp);
            return new BufferedIt(buf);
        }
        if (!buf.isEmpty()) {
            buf.sort(cmp);
            spills.add(spillToDisk(buf));
            buf.clear();
        }
        return new KWayMergeIt(spills, cmp);
    }

    /** Orders on (Chrom, Pos). A null key sorts first rather than throwing. */
    private Comparator<Object[]> sortComparator() {
        return (a, b) -> {
            int c = compareNullsFirst((String) a[0], (String) b[0]);
            if (c != 0) return c;
            Number pa = (Number) a[1];
            Number pb = (Number) b[1];
            if (pa == null || pb == null) return pa == pb ? 0 : (pa == null ? -1 : 1);
            return Long.compare(pa.longValue(), pb.longValue());
        };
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

    private RecordBatch batchFrom(List<Object[]> rows, int offset, int n) {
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
        return new RecordBatch(schema, cols, n);
    }

    private final class BufferedIt implements CloseableBatchIterator {
        private final List<Object[]> rows;
        private int offset;

        BufferedIt(List<Object[]> rows) {
            this.rows = rows;
        }

        @Override
        public boolean hasNext() {
            return offset < rows.size();
        }

        @Override
        public RecordBatch next() {
            if (!hasNext()) throw new NoSuchElementException();
            int n = Math.min(OUT_BATCH_SIZE, rows.size() - offset);
            RecordBatch b = batchFrom(rows, offset, n);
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

        KWayMergeIt(List<Path> spills, Comparator<Object[]> cmp) {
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
            RecordBatch b = batchFrom(pulled, 0, pulled.size());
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
