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
 * Groups within a bin come out in first-appearance order. Old gorpipe leaves that order
 * unspecified (it uses a hash map); first-appearance at least makes it deterministic.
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
        List<Object[]> out = new ArrayList<>();

        String curChr = null;
        int curBin = -1;
        Map<GroupKey, Group> groups = new LinkedHashMap<>();
        GroupKey probe = new GroupKey(groupColIdx.length);
        // -cdist counts distinct rows, which means rendering each row; nothing else needs that, so
        // it is only done when asked for.
        boolean needRowText = aggs.stream().anyMatch(a -> a.fn() == AggFn.CDIST);
        StringBuilder rowText = needRowText ? new StringBuilder() : null;

        // Aggregates that can be taken over a whole run of rows at once, through the model's own
        // kernels, rather than a row at a time. Everything else keeps the row path: a median or a
        // set needs each value, -cdist needs each row rendered, and -gc scatters a group's rows so
        // there is no run to take.
        boolean byRun = groupColIdx.length == 0 && aggs.stream().allMatch(GroupWindowExec::rangeable);
        AggregateKernel aggregate = byRun
                ? ctx.rowModel().kernel(AggregateKernel.class).orElseGet(Kernels::genericAggregate)
                : null;
        RunKernel runs = ctx.rowModel().kernel(RunKernel.class).orElseGet(Kernels::genericRun);
        KeyKernel keys = ctx.rowModel().kernel(KeyKernel.class).orElseGet(Kernels::genericKeys);

        try (CloseableBatchIterator inner = input.execute(ctx)) {
            while (inner.hasNext()) {
                // Everything needed is accumulated here, so the input batch is done with it.
                try (RecordBatch b = inner.next()) {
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
                            if (curChr == null || !groupChr.equals(curChr) || bin != curBin) {
                                flush(out, groups, curChr, curBin);
                                curChr = groupChr;
                                curBin = bin;
                            }
                            loadKey(probe, b, i, keys);
                            Group g = groups.get(probe);
                            if (g == null) {
                                GroupKey stored = probe.materialize();
                                g = new Group(stored, posCol.getInt(i));
                                groups.put(stored, g);
                            }
                            g.acceptRange(b, i, j, aggregate);
                            i = j;
                        }
                        r = chrEnd;
                    }
                    continue;
                }
                for (int r = 0; r < b.rowCount(); r++) {
                    String chr = chrCol.getString(r);
                    int pos = posCol.getInt(r);
                    String groupChr = mode == BinMode.GENOME ? GENOME_KEY : chr;
                    int bin = binOf(pos);
                    if (curChr == null || !groupChr.equals(curChr) || bin != curBin) {
                        flush(out, groups, curChr, curBin);
                        curChr = groupChr;
                        curBin = bin;
                    }
                    loadKey(probe, b, r, keys);
                    Group g = groups.get(probe);
                    if (g == null) {
                        GroupKey stored = probe.materialize();
                        g = new Group(stored, pos);
                        groups.put(stored, g);
                    }
                    g.accept(b, r, rowText);
                }
                }
            }
            flush(out, groups, curChr, curBin);
        }

        rowsOut.addAndGet(out.size());
        return new GroupsIterator(out, ctx.rowModel(), org.gorpipe.gornew.api.Batches.rows());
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

    private int binOf(int pos) {
        return switch (mode) {
            case NUMERIC -> (pos / binSize) * binSize;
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

    private void flush(List<Object[]> out, Map<GroupKey, Group> groups, String chr, int bin) {
        if (chr == null) return;
        for (Group g : groups.values()) {
            out.add(g.emit(chr, bin));
        }
        groups.clear();
    }

    private int stopFor(int bin) {
        return switch (mode) {
            case NUMERIC -> bin + binSize;
            case CHROM, GENOME -> WHOLE_BIN_STOP;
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
                if (v.isNull(r)) continue;
                if (spec.isNumeric()) {
                    double d = v.getDouble(r);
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
                    if (lisBuf[a] != null) appendLis(a, format(spec, d));
                } else {
                    String s = v.getString(r);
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
            if (sb.length() > 0) sb.append(sep);
            sb.append(s);
        }

        Object[] emit(String chr, int bin) {
            Object[] row = new Object[outSchema.size()];
            int c = 0;
            row[c++] = chr;
            if (binned) {
                row[c++] = bin;
                row[c++] = stopFor(bin);
            } else {
                row[c++] = firstPos;
            }
            for (String k : key.values) row[c++] = k;
            for (int a = 0; a < aggs.size(); a++) {
                row[c++] = value(a);
            }
            return row;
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

        private String truncate(String s) {
            return s.length() <= setLen ? s : s.substring(0, setLen);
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
     * The groups, handed on in batches of the configured size, each built only when asked for.
     *
     * All the groups are known before the first is handed on — the input is read to the end
     * first — so this only keeps the batches to the size every other step uses.
     */
    private final class GroupsIterator implements CloseableBatchIterator {
        private final List<Object[]> rows;
        private final org.gorpipe.gornew.api.RowModel model;
        private final int batchRows;
        private int next;

        GroupsIterator(List<Object[]> rows, org.gorpipe.gornew.api.RowModel model, int batchRows) {
            this.rows = rows;
            this.model = model;
            this.batchRows = batchRows;
        }

        @Override
        public boolean hasNext() {
            return next < rows.size();
        }

        @Override
        public RecordBatch next() {
            if (next >= rows.size()) throw new NoSuchElementException();
            int to = Math.min(rows.size(), next + batchRows);
            RecordBatch b = buildBatch(rows.subList(next, to), model);
            next = to;
            return b;
        }

        @Override
        public void close() {}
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
