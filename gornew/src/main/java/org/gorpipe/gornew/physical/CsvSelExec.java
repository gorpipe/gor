package org.gorpipe.gornew.physical;

import org.gorpipe.exceptions.GorDataException;
import org.gorpipe.gor.util.ColumnCompressUtil;
import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.ExecutionContext;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.RowModel;
import org.gorpipe.gornew.api.Schema;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.DataFormatException;

/**
 * CSVSEL without {@code -vcf}, as old gorpipe's CsvSelAnalysis answers it. The rows of one
 * position are taken in, each row's values cell kept under its group and bucket — a later row of
 * the same group and bucket in its place — and when the position is passed the groups are written
 * out in the order of their {@code -gc} cells joined by tabs, as text: each the selected tags'
 * values, as one cell, or with {@code -tag} a row for each tag whose value is not hidden. A tag
 * whose bucket has no row in the group is given the unknown value, or fails without one. Without
 * {@code -gc} there is one group, written for every position that has a row, whatever its bucket.
 *
 * A value is read from its row's values cell alone: with {@code -vs} the tag's place times the
 * size on, with {@code -s} the place'th item between separators. A cell holding a compressed
 * value ({@code zip::}) is inflated first, as old gorpipe's InflateAnalysis does.
 */
public final class CsvSelExec implements PhysicalPlan {
    private final PhysicalPlan input;
    private final Schema outSchema;
    private final int[] groupCols;
    private final int bucketCol;
    private final int valuesCol;
    private final int valSize;
    private final char sep;
    private final String unknown;
    private final boolean perTag;
    private final Set<String> hide;
    private final CsvSelTable table;
    private final AtomicLong rowsOut = new AtomicLong();

    public CsvSelExec(PhysicalPlan input, Schema outSchema, int[] groupCols, int bucketCol, int valuesCol,
                      int valSize, char sep, String unknown, boolean perTag, Set<String> hide, CsvSelTable table) {
        this.input = input;
        this.outSchema = outSchema;
        this.groupCols = groupCols.clone();
        this.bucketCol = bucketCol;
        this.valuesCol = valuesCol;
        this.valSize = valSize;
        this.sep = sep;
        this.unknown = unknown;
        this.perTag = perTag;
        this.hide = hide;
        this.table = table;
    }

    @Override
    public Schema schema() {
        return outSchema;
    }

    @Override
    public CloseableBatchIterator execute(ExecutionContext ctx) {
        return new Rows(input.execute(ctx), ctx.rowModel(), Math.max(1, ctx.defaultBatchSize()));
    }

    private final class Rows implements CloseableBatchIterator {
        private final CloseableBatchIterator inner;
        private final RowModel model;
        private final int batchRows;
        private final ArrayDeque<RecordBatch> ready = new ArrayDeque<>();
        private final Out out;

        /** The position being taken in, and its groups' values cells by bucket; none before the first row. */
        private String chrom;
        private int pos;
        private final Map<String, Group> groups = new TreeMap<>();
        private final StringBuilder key = new StringBuilder();
        private final StringBuilder joinedValues = new StringBuilder();
        private boolean done;
        private GorDataException failure;

        Rows(CloseableBatchIterator inner, RowModel model, int batchRows) {
            this.inner = inner;
            this.model = model;
            this.batchRows = batchRows;
            this.out = new Out(outSchema.size());
        }

        @Override
        public boolean hasNext() {
            while (ready.isEmpty() && !done) {
                try {
                    if (inner.hasNext()) {
                        try (RecordBatch b = inner.next()) {
                            take(b);
                        }
                    } else {
                        if (chrom != null) writePosition();
                        chrom = null;
                        flush();
                        done = true;
                    }
                } catch (GorDataException e) {
                    // The rows written before the failure go on first, as old gorpipe's do, so a
                    // step after that wants no more than they are never sees it.
                    flush();
                    failure = e;
                    done = true;
                }
            }
            if (ready.isEmpty() && failure != null) {
                GorDataException e = failure;
                failure = null;
                throw e;
            }
            return !ready.isEmpty();
        }

        @Override
        public RecordBatch next() {
            if (!hasNext()) throw new NoSuchElementException();
            return ready.pollFirst();
        }

        @Override
        public void close() {
            for (RecordBatch b : ready) b.close();
            ready.clear();
            inner.close();
        }

        private void take(RecordBatch b) {
            int n = b.rowCount();
            ColumnVector chroms = b.column(0);
            ColumnVector positions = b.column(1);
            ColumnVector buckets = b.column(bucketCol);
            ColumnVector values = b.column(valuesCol);
            for (int r = 0; r < n; r++) {
                String c = chroms.getString(r);
                int p = positions.getInt(r);
                if (chrom == null || p != pos || !chrom.equals(c)) {
                    if (chrom != null) writePosition();
                    chrom = c;
                    pos = p;
                }
                int bucket = table.bucket(text(buckets, r));
                Group group;
                if (groupCols.length == 0) {
                    group = groups.computeIfAbsent("", k -> new Group(table.bucketCount()));
                } else {
                    if (bucket < 0) continue;
                    group = groups.computeIfAbsent(keyOf(b, r), k -> new Group(table.bucketCount()));
                }
                if (bucket >= 0) group.set(bucket, inflated(text(values, r)));
            }
            if (out.rows >= batchRows) flush();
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

        /** Writes the position's groups, in order, and forgets them. */
        private void writePosition() {
            String head = chrom + '\t' + pos;
            for (Map.Entry<String, Group> g : groups.entrySet()) {
                String line = groupCols.length == 0 ? head : head + '\t' + g.getKey();
                Group cells = g.getValue();
                if (perTag) {
                    writeTagRows(line, cells);
                } else {
                    out.row(joined(line, cells));
                }
                if (out.rows >= batchRows) flush();
            }
            groups.clear();
        }

        private void writeTagRows(String line, Group cells) {
            for (int t = 0; t < table.tagCount(); t++) {
                String cell = cells.cells[table.bucketOf(t)];
                String v;
                if (cell == null) {
                    v = missing(line);
                } else {
                    v = valueOf(cells, cell, t);
                    if (hide != null && hide.contains(v)) continue;
                }
                out.row(line + '\t' + table.tag(t) + '\t' + v);
                if (out.rows >= batchRows) flush();
            }
        }

        private String joined(String line, Group cells) {
            StringBuilder sb = joinedValues;
            sb.setLength(0);
            sb.append(line).append('\t');
            for (int t = 0; t < table.tagCount(); t++) {
                if (t > 0 && valSize == 0) sb.append(sep);
                String cell = cells.cells[table.bucketOf(t)];
                if (cell == null) {
                    sb.append(missing(line));
                } else {
                    int from = valueStart(cells, cell, t);
                    sb.append(cell, from, valueEnd(cells, cell, from, t));
                }
            }
            return sb.toString();
        }

        private String missing(String line) {
            if (unknown == null) {
                throw new GorDataException("Problem with input data when generating row: " + line + "\n\n");
            }
            return unknown;
        }

        /** Tag {@code t}'s value in its bucket's values cell. */
        private String valueOf(Group g, String cell, int t) {
            int from = valueStart(g, cell, t);
            return cell.substring(from, valueEnd(g, cell, from, t));
        }

        /** Where tag {@code t}'s value starts in its bucket's values cell. */
        private int valueStart(Group g, String cell, int t) {
            int place = table.placeOf(t);
            if (valSize > 0) return place * valSize;
            if (place == 0) return 0;
            int[] seps = g.separators(table.bucketOf(t), sep);
            if (place > seps.length) throw short_(cell, t);
            return seps[place - 1] + 1;
        }

        /** Where the value starting at {@code from} ends. */
        private int valueEnd(Group g, String cell, int from, int t) {
            if (valSize > 0) {
                if (from + valSize > cell.length()) throw short_(cell, t);
                return from + valSize;
            }
            int[] seps = g.separators(table.bucketOf(t), sep);
            int place = table.placeOf(t);
            return place < seps.length ? seps[place] : cell.length();
        }

        private GorDataException short_(String cell, int t) {
            return new GorDataException("Missing values in searching for tag " + table.tag(t) + " no " + t
                    + " in output\nin values\n" + cell + "\n\n");
        }

        private void flush() {
            if (out.rows == 0) return;
            ready.addLast(out.build(model));
        }
    }

    /**
     * A group's values cells by bucket, and where each cell's separators are, found once for the
     * cell when a value is first read from it by separator.
     */
    private static final class Group {
        final String[] cells;
        private final int[][] separators;

        Group(int buckets) {
            cells = new String[buckets];
            separators = new int[buckets][];
        }

        void set(int bucket, String cell) {
            cells[bucket] = cell;
            separators[bucket] = null;
        }

        int[] separators(int bucket, char sep) {
            int[] at = separators[bucket];
            if (at == null) {
                String cell = cells[bucket];
                int n = 0;
                for (int i = cell.indexOf(sep); i >= 0; i = cell.indexOf(sep, i + 1)) n++;
                at = new int[n];
                n = 0;
                for (int i = cell.indexOf(sep); i >= 0; i = cell.indexOf(sep, i + 1)) at[n++] = i;
                separators[bucket] = at;
            }
            return at;
        }
    }

    private static String inflated(String cell) {
        if (!cell.startsWith(ColumnCompressUtil.MAGIC)) return cell;
        try {
            return ColumnCompressUtil.inflate(cell);
        } catch (DataFormatException e) {
            throw new GorDataException("Cannot inflate a compressed values cell", e);
        }
    }

    static String text(ColumnVector v, int r) {
        return v.isNull(r) ? "" : v.getString(r);
    }

    /** Output rows gathered as lines until a batch of them is built. */
    private final class Out {
        private final int width;
        private byte[] block = new byte[4096];
        private int used;
        private final List<int[]> cellEnds = new ArrayList<>();
        private final List<Integer> starts = new ArrayList<>();
        int rows;

        Out(int width) {
            this.width = width;
        }

        void row(String line) {
            byte[] bytes = line.getBytes(StandardCharsets.UTF_8);
            if (used + bytes.length > block.length) block = Arrays.copyOf(block, Math.max(block.length * 2, used + bytes.length));
            System.arraycopy(bytes, 0, block, used, bytes.length);
            int[] ends = new int[width];
            int c = 0;
            for (int i = 0; i < bytes.length; i++) if (bytes[i] == '\t') ends[c++] = used + i;
            ends[c] = used + bytes.length;
            starts.add(used);
            cellEnds.add(ends);
            used += bytes.length;
            rows++;
        }

        RecordBatch build(RowModel model) {
            int n = rows;
            try (RowModel.BatchBuilder builder = model.newBuilder(outSchema, n)) {
                builder.expectLineBytes(used);
                for (int r = 0; r < n; r++) {
                    int from = starts.get(r);
                    int[] ends = cellEnds.get(r);
                    if (builder.appendLine(r, block, from, ends, 0)) continue;
                    int start = from;
                    for (int c = 0; c < width; c++) {
                        builder.setFromText(c, r, block, start, ends[c]);
                        start = ends[c] + 1;
                    }
                }
                rowsOut.addAndGet(n);
                RecordBatch b = builder.build(n);
                used = 0;
                rows = 0;
                starts.clear();
                cellEnds.clear();
                return b;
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
        return "CsvSelExec(" + (perTag ? "tag, " : "") + (valSize > 0 ? "vs=" + valSize : "s='" + sep + "'")
                + ", tags=" + table.tagCount() + ")";
    }
}
