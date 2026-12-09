package org.gorpipe.gornew.physical;

import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.DoubleColumn;
import org.gorpipe.gornew.api.ExecutionContext;
import org.gorpipe.gornew.api.IntColumn;
import org.gorpipe.gornew.api.NullBitmap;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.api.kernels.AggregateKernel;
import org.gorpipe.gornew.api.kernels.KeyKernel;
import org.gorpipe.gornew.api.kernels.Kernels;
import org.gorpipe.gornew.api.kernels.RunKernel;
import org.gorpipe.gornew.api.StringColumn;
import org.gorpipe.gornew.logical.AggFn;
import org.gorpipe.gornew.logical.AggSpec;
import org.gorpipe.gornew.logical.BinMode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * GROUP. Rows are binned on position and, within a bin, grouped by the {@code -gc} columns; each
 * group accumulates whatever the requested aggregates need. Bins are closed and emitted as the
 * genomically ordered input moves past them, so only one bin is ever held in memory.
 *
 * Groups within a bin come out sorted by their {@code -gc} values joined with tabs, compared as
 * text — the order old gorpipe gives them.
 */
public final class GroupWindowExec implements PhysicalPlan {
    private static final int WHOLE_BIN_STOP = 1_000_000_000;
    private static final String GENOME_KEY = "chrA";

    private final PhysicalPlan input;
    private final BinMode mode;
    private final int binSize;
    private final List<AggSpec> aggs;
    private final int[] aggSourceIdx;
    private final int[] groupColIdx;
    private final Schema outSchema;
    private final boolean binned;
    private final int setLen;
    private final String sep;
    private final AtomicLong rowsOut = new AtomicLong();

    public GroupWindowExec(PhysicalPlan input, BinMode mode, int binSize, List<AggSpec> aggs,
                           int[] aggSourceIdx, Schema outSchema, int[] groupColIdx,
                           boolean binned, int setLen, String sep) {
        this.input = input;
        this.mode = mode;
        this.binSize = binSize;
        this.aggs = List.copyOf(aggs);
        this.aggSourceIdx = aggSourceIdx.clone();
        this.groupColIdx = groupColIdx.clone();
        this.outSchema = outSchema;
        this.binned = binned;
        this.setLen = setLen;
        this.sep = sep;
    }

    public GroupWindowExec(PhysicalPlan input, BinMode mode, int binSize, List<AggSpec> aggs,
                           int[] aggSourceIdx, Schema outSchema) {
        this(input, mode, binSize, aggs, aggSourceIdx, outSchema, new int[0], true, 10000, ",");
    }

    public GroupWindowExec(PhysicalPlan input, int binSize, List<AggSpec> aggs, int[] aggSourceIdx, Schema outSchema) {
        this(input, BinMode.NUMERIC, binSize, aggs, aggSourceIdx, outSchema);
    }

    @Override
    public Schema schema() {
        return outSchema;
    }

    @Override
    public CloseableBatchIterator execute(ExecutionContext ctx) {
        return new StreamingGroups(input.execute(ctx), new Grouper(ctx), ctx.rowModel(),
                ctx.defaultBatchSize());
    }

    /**
     * The groups of the bin being read, and the aggregation state for them.
     *
     * Rows are added a batch at a time; whenever a row falls in a new bin — the genomically
     * ordered input has moved past the last one — that bin's groups are complete and handed out.
     */
    private final class Grouper {
        private String curChr;
        private int curBin = -1;
        private final Map<GroupKey, Group> groups = new LinkedHashMap<>();
        private final GroupKey probe = new GroupKey(groupColIdx.length);
        private final StringBuilder rowText;
        private final boolean byRun;
        private final AggregateKernel aggregate;
        private final RunKernel runs;
        private final KeyKernel keys;
        private final Map<String, Integer> chromosomeSizes;

        Grouper(ExecutionContext ctx) {
            this.chromosomeSizes = ctx.chromosomeSizes();
            // -cdist counts distinct rows, which means rendering each row; nothing else needs
            // that, so it is only done when asked for.
            boolean needRowText = aggs.stream().anyMatch(a -> a.fn() == AggFn.CDIST);
            this.rowText = needRowText ? new StringBuilder() : null;
            // Aggregates that can be taken over a whole run of rows at once, through the model's
            // own kernels, rather than a row at a time. Everything else keeps the row path: a
            // median or a set needs each value, -cdist needs each row rendered, and -gc scatters a
            // group's rows so there is no run to take.
            this.byRun = groupColIdx.length == 0 && aggs.stream().allMatch(GroupWindowExec::rangeable);
            this.aggregate = byRun
                    ? ctx.rowModel().kernel(AggregateKernel.class).orElseGet(Kernels::genericAggregate)
                    : null;
            this.runs = ctx.rowModel().kernel(RunKernel.class).orElseGet(Kernels::genericRun);
            this.keys = ctx.rowModel().kernel(KeyKernel.class).orElseGet(Kernels::genericKeys);
        }

        /** Adds a batch's rows, putting the groups of every bin they move past into {@code out}. */
        void add(RecordBatch b, List<Object[]> out) {
            ColumnVector chrCol = b.column(0);
            ColumnVector posCol = b.column(1);
            if (byRun) {
                int r = 0;
                int rows = b.rowCount();
                while (r < rows) {
                    // One chromosome at a time, found through the model rather than by asking
                    // for every row's value — which under Arrow means a String per row.
                    int chrEnd = runs.runEnd(chrCol, r, rows);
                    String chr = chrCol.getString(r);
                    String groupChr = mode == BinMode.GENOME ? GENOME_KEY : chr;
                    int i = r;
                    while (i < chrEnd) {
                        int bin = binOf(posCol.getInt(i));
                        int j = i + 1;
                        while (j < chrEnd && binOf(posCol.getInt(j)) == bin) j++;
                        enter(groupChr, bin, out);
                        group(b, i, posCol).acceptRange(b, i, j, aggregate);
                        i = j;
                    }
                    r = chrEnd;
                }
                return;
            }
            int rows = b.rowCount();
            int r = 0;
            while (r < rows) {
                // The chromosome once a run, as above, rather than a String a row.
                int chrEnd = runs.runEnd(chrCol, r, rows);
                String chr = chrCol.getString(r);
                String groupChr = mode == BinMode.GENOME ? GENOME_KEY : chr;
                for (int i = r; i < chrEnd; i++) {
                    enter(groupChr, binOf(posCol.getInt(i)), out);
                    group(b, i, posCol).accept(b, i, rowText);
                }
                r = chrEnd;
            }
        }

        /** The input is done: the last bin's groups go into {@code out}. */
        void finish(List<Object[]> out) {
            flush(out, groups, curChr, curBin, chromosomeSizes);
            curChr = null;
        }

        /** Moves to the given bin, handing out the previous one's groups if it is a new one. */
        private void enter(String groupChr, int bin, List<Object[]> out) {
            if (curChr == null || !groupChr.equals(curChr) || bin != curBin) {
                flush(out, groups, curChr, curBin, chromosomeSizes);
                curChr = groupChr;
                curBin = bin;
            }
        }

        /** The group of row {@code r}, made on its first row. */
        private Group group(RecordBatch b, int r, ColumnVector posCol) {
            loadKey(probe, b, r, keys);
            Group g = groups.get(probe);
            if (g == null) {
                GroupKey stored = probe.materialize();
                g = new Group(stored, posCol.getInt(r));
                groups.put(stored, g);
            }
            return g;
        }
    }

    /**
     * Loads the current row's grouping values into the reusable probe key.
     *
     * The probe is only used to look the group up; a fresh key is stored just once per group, on
     * the miss. Building a list per row cost an allocation for every row of the input.
     */
    private void loadKey(GroupKey probe, RecordBatch b, int r, KeyKernel keys) {
        probe.probe(b, r, groupColIdx, keys);
    }

    /**
     * A group's identity: its grouping-column values.
     *
     * Two states. A stored key owns its values, because it outlives the batch they came from. A
     * probe points at a row instead and is hashed and compared where the values lie — through the
     * model's key kernel — so looking a row up costs nothing, and the values are only built when
     * the group turns out to be new. Building them for every row was most of what GROUP with -gc
     * spent its time on, and all but the first of each group were thrown away.
     */
    private static final class GroupKey {
        final String[] values;
        private int hash;
        /** Set while this is a probe: the row it stands for. */
        private RecordBatch batch;
        private int row;
        private int[] cols;
        private KeyKernel kernel;

        GroupKey(int n) {
            this.values = new String[n];
        }

        /** Points this probe at a row. Nothing is read until it is hashed or compared. */
        void probe(RecordBatch batch, int row, int[] cols, KeyKernel kernel) {
            this.batch = batch;
            this.row = row;
            this.cols = cols;
            this.kernel = kernel;
            this.hash = cols.length == 0 ? 1 : kernel.hashRow(batch, row, cols);
        }

        /** The values this probe stands for, as a key that can be stored. */
        GroupKey materialize() {
            GroupKey k = new GroupKey(values.length);
            for (int i = 0; i < cols.length; i++) {
                ColumnVector v = batch.column(cols[i]);
                k.values[i] = v.isNull(row) ? "" : v.getString(row);
            }
            k.hash = hash;
            return k;
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof GroupKey k)) return false;
            // A probe against a stored key, which is the only comparison a hash map makes here.
            if (batch != null) return kernel.rowMatches(batch, row, cols, k.values);
            if (k.batch != null) return k.kernel.rowMatches(k.batch, k.row, k.cols, values);
            return java.util.Arrays.equals(values, k.values);
        }

        @Override
        public int hashCode() {
            return hash;
        }
    }

    /**
     * The start of the bin a position falls in. A bin of size n starting at s holds positions
     * s+1 to s+n — positions count from 1 — as old gorpipe has it.
     */
    private int binOf(int pos) {
        return switch (mode) {
            case NUMERIC -> ((pos - 1) / binSize) * binSize;
            case CHROM, GENOME -> 0;
        };
    }

    /**
     * Whether an aggregate can be taken over a run of rows rather than row by row.
     *
     * A count needs only how many rows there were; a numeric sum, average, minimum or maximum can
     * be combined from partial results, which is what the kernel returns. A standard deviation
     * needs a sum of squares, a median or a set needs every value, and a text minimum orders
     * strings — none of those go through the kernel, so their queries keep the row path.
     */
    private static boolean rangeable(AggSpec spec) {
        if (spec.fn() == AggFn.COUNT) return true;
        if (!spec.isNumeric() || spec.sourceCol() == null) return false;
        return switch (spec.fn()) {
            case SUM, AVG, MIN, MAX -> true;
            default -> false;
        };
    }

    private void flush(List<Object[]> out, Map<GroupKey, Group> groups, String chr, int bin,
                       Map<String, Integer> chromosomeSizes) {
        if (chr == null) return;
        int stop = stopFor(chr, bin, chromosomeSizes);
        if (groupColIdx.length == 0 || groups.size() < 2) {
            for (Group g : groups.values()) out.add(g.emit(chr, bin, stop));
        } else if (groupColIdx.length == 1) {
            // One grouping column: its value is the whole key, with nothing to join.
            List<Group> sorted = new ArrayList<>(groups.values());
            sorted.sort((x, y) -> x.key.values[0].compareTo(y.key.values[0]));
            for (Group g : sorted) out.add(g.emit(chr, bin, stop));
        } else {
            List<Map.Entry<String, Group>> sorted = new ArrayList<>(groups.size());
            for (Map.Entry<GroupKey, Group> e : groups.entrySet()) {
                sorted.add(Map.entry(String.join("\t", e.getKey().values), e.getValue()));
            }
            sorted.sort(Map.Entry.comparingByKey());
            for (Map.Entry<String, Group> e : sorted) out.add(e.getValue().emit(chr, bin, stop));
        }
        groups.clear();
    }

    /**
     * Where a bin ends: a numeric bin after its size; a chromosome's at the chromosome's length
     * in the reference build, or at {@link #WHOLE_BIN_STOP} for one the build does not know, as
     * old gorpipe does; the genome's at {@link #WHOLE_BIN_STOP}.
     */
    private int stopFor(String chr, int bin, Map<String, Integer> chromosomeSizes) {
        return switch (mode) {
            case NUMERIC -> bin + binSize;
            case CHROM -> chromosomeSizes.getOrDefault(chr, WHOLE_BIN_STOP);
            case GENOME -> WHOLE_BIN_STOP;
        };
    }

    /** Per-group accumulators. Only the state the requested aggregates need is kept. */
    private final class Group {
        private final GroupKey key;
        private final int firstPos;
        private long count;
        private final long[] ns;
        private final double[] sums;
        private final double[] sqSums;
        private final double[] fMin;
        private final double[] fMax;
        private final String[] aMin;
        private final String[] aMax;
        private final List<Double>[] fList;
        private final List<String>[] aList;
        private final StringBuilder[] lisBuf;
        /** Full row texts seen in this group, for -cdist. Null when -cdist was not requested. */
        private final Set<String> distinctRows;

        @SuppressWarnings("unchecked")
        Group(GroupKey key, int firstPos) {
            this.key = key;
            this.firstPos = firstPos;
            int n = aggs.size();
            boolean cdist = false;
            for (AggSpec a : aggs) {
                if (a.fn() == AggFn.CDIST) cdist = true;
            }
            this.distinctRows = cdist ? new java.util.HashSet<>() : null;
            this.ns = new long[n];
            this.sums = new double[n];
            this.sqSums = new double[n];
            this.fMin = new double[n];
            this.fMax = new double[n];
            this.aMin = new String[n];
            this.aMax = new String[n];
            this.fList = new List[n];
            this.aList = new List[n];
            this.lisBuf = new StringBuilder[n];
            for (int a = 0; a < n; a++) {
                AggSpec spec = aggs.get(a);
                if (needsValueList(spec)) {
                    if (spec.isNumeric()) fList[a] = new ArrayList<>();
                    else aList[a] = new ArrayList<>();
                }
                if (spec.fn() == AggFn.LIS) lisBuf[a] = new StringBuilder();
            }
        }

        private boolean needsValueList(AggSpec spec) {
            return spec.fn() == AggFn.MED || spec.fn() == AggFn.SET || spec.fn() == AggFn.DIS;
        }

        void accept(RecordBatch b, int r, StringBuilder rowText) {
            count++;
            if (distinctRows != null) {
                // Old gorpipe counts distinct rows, so the whole row is what identifies one.
                rowText.setLength(0);
                int ncols = b.schema().size();
                for (int c = 0; c < ncols; c++) {
                    if (c > 0) rowText.append('\t');
                    ColumnVector v = b.column(c);
                    if (!v.isNull(r)) v.appendTo(rowText, r);
                }
                distinctRows.add(rowText.toString());
            }
            for (int a = 0; a < aggs.size(); a++) {
                AggSpec spec = aggs.get(a);
                if (spec.sourceCol() == null) continue;
                ColumnVector v = b.column(aggSourceIdx[a]);
                // An empty cell is no number, and passed over; as text it is the empty string,
                // which old gorpipe lists, counts and compares like any other.
                if (v.isNull(r) && spec.isNumeric()) continue;
                if (spec.isNumeric()) {
                    double d = org.gorpipe.gornew.api.AsciiDoubles.asOldGorpipe(v, r);
                    // A cell old gorpipe reads no number from, NaN included, is passed over.
                    if (Double.isNaN(d)) continue;
                    if (ns[a] == 0) {
                        fMin[a] = d;
                        fMax[a] = d;
                    } else {
                        if (d < fMin[a]) fMin[a] = d;
                        if (d > fMax[a]) fMax[a] = d;
                    }
                    sums[a] += d;
                    sqSums[a] += d * d;
                    if (fList[a] != null) fList[a].add(d);
                    // Old gorpipe lists the cell as written, not the number it reads from it.
                    if (lisBuf[a] != null) appendLis(a, v.getString(r));
                } else {
                    String s = v.isNull(r) ? "" : v.getString(r);
                    if (s == null) s = "";
                    if (ns[a] == 0) {
                        aMin[a] = s;
                        aMax[a] = s;
                    } else {
                        if (s.compareTo(aMin[a]) < 0) aMin[a] = s;
                        if (s.compareTo(aMax[a]) > 0) aMax[a] = s;
                    }
                    if (aList[a] != null) aList[a].add(s);
                    if (lisBuf[a] != null) appendLis(a, s);
                }
                ns[a]++;
            }
        }

        /**
         * Takes in a whole run of rows through the model's kernel.
         *
         * The accumulators are the same ones the row path fills, so a group whose rows arrive in
         * several runs — or several batches — combines them the same way, and everything
         * downstream of here is unchanged.
         */
        void acceptRange(RecordBatch b, int from, int to, AggregateKernel kernel) {
            count += to - from;
            for (int a = 0; a < aggs.size(); a++) {
                AggSpec spec = aggs.get(a);
                if (spec.sourceCol() == null) continue;
                ColumnVector v = b.column(aggSourceIdx[a]);
                AggregateKernel.Stats stats = kernel.stats(v, from, to);
                if (stats == null) continue;
                if (ns[a] == 0) {
                    fMin[a] = stats.min();
                    fMax[a] = stats.max();
                } else {
                    if (stats.min() < fMin[a]) fMin[a] = stats.min();
                    if (stats.max() > fMax[a]) fMax[a] = stats.max();
                }
                sums[a] += stats.total();
                ns[a] += stats.count();
            }
        }

        private void appendLis(int a, String s) {
            StringBuilder sb = lisBuf[a];
            // After every value before it, an empty one too, as old gorpipe has it.
            if (ns[a] > 0) sb.append(sep);
            sb.append(s);
        }

        Object[] emit(String chr, int bin, int stop) {
            Object[] row = new Object[outSchema.size()];
            int c = 0;
            row[c++] = chr;
            if (binned) {
                row[c++] = bin;
                row[c++] = stop;
            } else {
                row[c++] = firstPos;
            }
            for (String k : key.values) {
                row[c] = keyValue(k, outSchema.field(c).type());
                c++;
            }
            for (int a = 0; a < aggs.size(); a++) {
                row[c++] = value(a);
            }
            return row;
        }

        /**
         * A grouping value, held as text so groups sort as old gorpipe sorts them, as the type its
         * column has. An empty one is a null cell.
         */
        private Object keyValue(String k, DataType type) {
            if (type == DataType.STRING) return k;
            if (k.isEmpty()) return null;
            return switch (type) {
                case INT -> Integer.parseInt(k);
                case LONG -> Long.parseLong(k);
                case DOUBLE -> Double.parseDouble(k);
                case BOOLEAN -> k.equals("1") || k.equalsIgnoreCase("true");
                case STRING -> k;
            };
        }

        private Object value(int a) {
            AggSpec spec = aggs.get(a);
            switch (spec.fn()) {
                case COUNT:
                    return count;
                case CDIST:
                    return (long) distinctRows.size();
                default:
                    break;
            }
            // An empty group renders as an empty cell, as in old gorpipe.
            if (ns[a] == 0) return null;
            boolean intCol = spec.colKind() == AggSpec.ColKind.INT;
            return switch (spec.fn()) {
                case MIN -> spec.isNumeric() ? numeric(intCol, fMin[a]) : aMin[a];
                case MAX -> spec.isNumeric() ? numeric(intCol, fMax[a]) : aMax[a];
                case MED -> median(a, spec, intCol);
                case SUM -> numeric(intCol, sums[a]);
                case AVG -> sums[a] / ns[a];
                case STD -> {
                    double mean = sums[a] / ns[a];
                    yield Math.sqrt(Math.abs(sqSums[a] / ns[a] - mean * mean));
                }
                case DIS -> (long) distinctValues(a).size();
                case SET -> truncate(String.join(sep, sortedDistinct(a, spec, intCol)));
                case LIS -> truncate(lisBuf[a].toString());
                default -> throw new IllegalStateException("Unhandled aggregate: " + spec.fn());
            };
        }

        private Object numeric(boolean intCol, double d) {
            return intCol ? (Object) (long) d : (Object) d;
        }

        /**
         * Old gorpipe takes the upper-middle element for integer columns and averages the two
         * middle values for float columns.
         */
        private Object median(int a, AggSpec spec, boolean intCol) {
            if (!spec.isNumeric()) {
                List<String> vals = new ArrayList<>(aList[a]);
                vals.sort(null);
                return vals.get(vals.size() / 2);
            }
            List<Double> vals = new ArrayList<>(fList[a]);
            vals.sort(null);
            if (intCol) return (long) (double) vals.get(vals.size() / 2);
            if (vals.size() % 2 == 0) {
                int mid = vals.size() / 2;
                return (vals.get(mid - 1) + vals.get(mid)) / 2.0;
            }
            return vals.get(vals.size() / 2);
        }

        private Set<String> distinctValues(int a) {
            Set<String> distinct = new LinkedHashSet<>();
            if (fList[a] != null) {
                for (double d : fList[a]) distinct.add(String.valueOf(d));
            } else if (aList[a] != null) {
                distinct.addAll(aList[a]);
            }
            return distinct;
        }

        private List<String> sortedDistinct(int a, AggSpec spec, boolean intCol) {
            if (spec.isNumeric()) {
                Set<Double> distinct = new LinkedHashSet<>(fList[a]);
                List<Double> sorted = new ArrayList<>(distinct);
                sorted.sort(null);
                List<String> out = new ArrayList<>(sorted.size());
                for (double d : sorted) out.add(format(spec, d));
                return out;
            }
            List<String> sorted = new ArrayList<>(new LinkedHashSet<>(aList[a]));
            sorted.sort(null);
            return sorted;
        }

        private String format(AggSpec spec, double d) {
            return spec.colKind() == AggSpec.ColKind.INT ? String.valueOf((long) d) : String.valueOf(d);
        }

        /** A list or set longer than -len is cut there and marked, as old gorpipe marks it. */
        private String truncate(String s) {
            return s.length() <= setLen ? s : s.substring(0, setLen) + "...";
        }
    }

    /**
     * Builds the result straight into the query's model rather than into heap arrays that would
     * then have to be copied again for a model that is not heap-backed.
     */
    private RecordBatch buildBatch(List<Object[]> rows, org.gorpipe.gornew.api.RowModel model) {
        int n = rows.size();
        int ncols = outSchema.size();
        try (org.gorpipe.gornew.api.RowModel.BatchBuilder builder = model.newBuilder(outSchema, n)) {
            for (int c = 0; c < ncols; c++) {
                DataType type = outSchema.field(c).type();
                for (int i = 0; i < n; i++) {
                    BatchCopy.setValue(builder, c, i, rows.get(i)[c], type);
                }
            }
            return builder.build(n);
        }
    }

    private static long toLong(Object v) {
        return v instanceof Number nn ? nn.longValue() : Long.parseLong(v.toString());
    }

    /**
     * The groups, handed on in batches of the query's size as the input is read.
     *
     * Only as much input is read as it takes to fill the next batch — a bin's groups are complete
     * once the input has moved past the bin — so memory holds one bin's groups plus a batch, and
     * the first groups reach the next step while the input is still being read.
     */
    private final class StreamingGroups implements CloseableBatchIterator {
        private final CloseableBatchIterator inner;
        private final Grouper grouper;
        private final org.gorpipe.gornew.api.RowModel model;
        private final int batchRows;
        /** Finished groups not yet handed on, from {@code from}. */
        private final List<Object[]> ready = new ArrayList<>();
        private int from;
        private boolean inputDone;
        private boolean closed;

        StreamingGroups(CloseableBatchIterator inner, Grouper grouper,
                        org.gorpipe.gornew.api.RowModel model, int batchRows) {
            this.inner = inner;
            this.grouper = grouper;
            this.model = model;
            this.batchRows = batchRows;
        }

        @Override
        public boolean hasNext() {
            if (closed) return false;
            if (ready.size() - from < batchRows && !inputDone && from > 0) {
                // Drop what was handed on before reading more; fewer than a batch remain.
                ready.subList(0, from).clear();
                from = 0;
            }
            while (ready.size() - from < batchRows && !inputDone) {
                if (inner.hasNext()) {
                    // Everything needed is accumulated, so the input batch is done with.
                    try (RecordBatch b = inner.next()) {
                        grouper.add(b, ready);
                    }
                } else {
                    grouper.finish(ready);
                    inputDone = true;
                }
            }
            return from < ready.size();
        }

        @Override
        public RecordBatch next() {
            if (!hasNext()) throw new NoSuchElementException();
            int to = Math.min(ready.size(), from + batchRows);
            RecordBatch b = buildBatch(ready.subList(from, to), model);
            rowsOut.addAndGet(to - from);
            from = to;
            return b;
        }

        @Override
        public void close() {
            if (closed) return;
            closed = true;
            ready.clear();
            inner.close();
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
        String binDesc = switch (mode) {
            case NUMERIC -> String.valueOf(binSize);
            case CHROM -> "chrom";
            case GENOME -> "genome";
        };
        return "GroupWindowExec(bin=" + binDesc + ", gc=" + groupColIdx.length
                + ", aggs=" + aggs.size() + ")";
    }

}
