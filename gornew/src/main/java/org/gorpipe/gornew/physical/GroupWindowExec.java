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
        Map<List<String>, Group> groups = new LinkedHashMap<>();

        try (CloseableBatchIterator inner = input.execute(ctx)) {
            while (inner.hasNext()) {
                // Everything needed is accumulated here, so the input batch is done with it.
                try (RecordBatch b = inner.next()) {
                ColumnVector chrCol = b.column(0);
                ColumnVector posCol = b.column(1);
                for (int r = 0; r < b.rowCount(); r++) {
                    String chr = chrCol.getString(r);
                    int pos = posCol.getInt(r);
                    String groupChr = mode == BinMode.GENOME ? GENOME_KEY : chr;
                    int bin = switch (mode) {
                        case NUMERIC -> (pos / binSize) * binSize;
                        case CHROM, GENOME -> 0;
                    };
                    if (curChr == null || !groupChr.equals(curChr) || bin != curBin) {
                        flush(out, groups, curChr, curBin);
                        curChr = groupChr;
                        curBin = bin;
                    }
                    List<String> key = keyOf(b, r);
                    Group g = groups.computeIfAbsent(key, k -> new Group(k, pos));
                    g.accept(b, r);
                }
                }
            }
            flush(out, groups, curChr, curBin);
        }

        RecordBatch batch = buildBatch(out, ctx.rowModel());
        rowsOut.addAndGet(batch.rowCount());
        return new SingleBatchIterator(batch);
    }

    private List<String> keyOf(RecordBatch b, int r) {
        if (groupColIdx.length == 0) return List.of();
        List<String> key = new ArrayList<>(groupColIdx.length);
        for (int idx : groupColIdx) {
            ColumnVector v = b.column(idx);
            key.add(v.isNull(r) ? "" : v.getString(r));
        }
        return key;
    }

    private void flush(List<Object[]> out, Map<List<String>, Group> groups, String chr, int bin) {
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
        private final List<String> key;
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
        private final Set<String> distinctKeys = new LinkedHashSet<>();

        @SuppressWarnings("unchecked")
        Group(List<String> key, int firstPos) {
            this.key = key;
            this.firstPos = firstPos;
            int n = aggs.size();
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

        void accept(RecordBatch b, int r) {
            count++;
            if (!key.isEmpty()) distinctKeys.add(String.join("\t", key));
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
            for (String k : key) row[c++] = k;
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
                    return (long) distinctKeys.size();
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

    private RecordBatch buildBatch(List<Object[]> rows, org.gorpipe.gornew.api.RowModel model) {
        int n = rows.size();
        int ncols = outSchema.size();
        List<ColumnVector> cols = new ArrayList<>(ncols);
        for (int c = 0; c < ncols; c++) {
            DataType t = outSchema.field(c).type();
            NullBitmap nulls = new NullBitmap(n);
            switch (t) {
                case STRING -> {
                    String[] arr = new String[n];
                    for (int i = 0; i < n; i++) {
                        Object v = rows.get(i)[c];
                        if (v == null) {
                            nulls.setNull(i);
                            arr[i] = "";
                        } else {
                            arr[i] = v.toString();
                        }
                    }
                    cols.add(new StringColumn(arr, nulls));
                }
                case INT -> {
                    int[] arr = new int[n];
                    for (int i = 0; i < n; i++) {
                        Object v = rows.get(i)[c];
                        if (v == null) nulls.setNull(i);
                        else arr[i] = (int) toLong(v);
                    }
                    cols.add(new IntColumn(arr, nulls));
                }
                case LONG -> {
                    // Integral text, not "25.0" — old gorpipe writes sums over -ic columns as longs.
                    long[] arr = new long[n];
                    for (int i = 0; i < n; i++) {
                        Object v = rows.get(i)[c];
                        if (v == null) nulls.setNull(i);
                        else arr[i] = ((Number) v).longValue();
                    }
                    cols.add(new org.gorpipe.gornew.api.LongColumn(arr, nulls));
                }
                case DOUBLE -> {
                    double[] arr = new double[n];
                    for (int i = 0; i < n; i++) {
                        Object v = rows.get(i)[c];
                        if (v == null) nulls.setNull(i);
                        else arr[i] = ((Number) v).doubleValue();
                    }
                    cols.add(new DoubleColumn(arr, nulls));
                }
                case BOOLEAN -> {
                    boolean[] arr = new boolean[n];
                    for (int i = 0; i < n; i++) {
                        Object v = rows.get(i)[c];
                        if (v == null) nulls.setNull(i);
                        else arr[i] = Boolean.parseBoolean(v.toString());
                    }
                    cols.add(new org.gorpipe.gornew.api.BooleanColumn(arr, nulls));
                }
            }
        }
        return model.wrap(outSchema, cols, n);
    }

    private static long toLong(Object v) {
        return v instanceof Number nn ? nn.longValue() : Long.parseLong(v.toString());
    }

    private static final class SingleBatchIterator implements CloseableBatchIterator {
        private RecordBatch b;

        SingleBatchIterator(RecordBatch b) {
            this.b = b;
        }

        @Override
        public boolean hasNext() {
            return b != null;
        }

        @Override
        public RecordBatch next() {
            if (b == null) throw new NoSuchElementException();
            RecordBatch r = b;
            b = null;
            return r;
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
