package org.gorpipe.gornew.physical;

import org.gorpipe.gornew.api.AsciiDoubles;
import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.ExecutionContext;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.RowModel;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.api.kernels.CopyKernel;
import org.gorpipe.gornew.logical.AggFn;
import org.gorpipe.gornew.logical.AggSpec;
import org.gorpipe.gornew.logical.BinMode;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicLong;

/**
 * GRANNO: the rows of a bin are held until the bin ends, their groups' aggregates taken as they
 * pass, and then each row is handed on with its group's aggregates after its cells.
 *
 * The aggregates are old gorpipe's GRANNO's (RangeAggregate's AggregateState), which differ from
 * GROUP's: a number column passes over a cell it reads no number from; a median is the middle
 * value; {@code -lis} lists the values read, in the order they came; the standard deviation is
 * the root of the variance as computed; {@code -set} and {@code -lis} keep values while they fit
 * in {@code setLen} characters. A group's aggregates are rendered once and added to each of its
 * rows as text.
 */
public final class GrannoExec implements PhysicalPlan {
    private final PhysicalPlan input;
    private final Schema outSchema;
    private final BinMode mode;
    private final int binSize;
    private final List<AggSpec> aggs;
    private final int[] groupCols;
    private final int setLen;
    private final String sep;
    /** The columns aggregated, in schema order; each aggregate's index among them, or -1. */
    private final int[] sourceIdx;
    private final AggSpec.ColKind[] kinds;
    private final int[] aggColumn;
    private final boolean collectLists;
    private final boolean useCdist;
    private final AtomicLong rowsOut = new AtomicLong();

    public GrannoExec(PhysicalPlan input, Schema outSchema, BinMode mode, int binSize, List<AggSpec> aggs,
                      int[] groupCols, int setLen, String sep) {
        this.input = input;
        this.outSchema = outSchema;
        this.mode = mode;
        this.binSize = binSize;
        this.aggs = List.copyOf(aggs);
        this.groupCols = groupCols.clone();
        this.setLen = setLen;
        this.sep = sep;
        Schema in = input.schema();
        Map<String, Integer> columns = new LinkedHashMap<>();
        List<AggSpec.ColKind> kindList = new ArrayList<>();
        aggColumn = new int[this.aggs.size()];
        boolean lists = false;
        boolean cdist = false;
        for (int a = 0; a < this.aggs.size(); a++) {
            AggSpec s = this.aggs.get(a);
            if (s.sourceCol() == null) {
                aggColumn[a] = -1;
                cdist |= s.fn() == AggFn.CDIST;
                continue;
            }
            Integer i = columns.get(s.sourceCol());
            if (i == null) {
                i = columns.size();
                columns.put(s.sourceCol(), i);
                kindList.add(s.colKind());
            }
            aggColumn[a] = i;
            lists |= s.fn() == AggFn.DIS || s.fn() == AggFn.MED || s.fn() == AggFn.SET || s.fn() == AggFn.LIS;
        }
        sourceIdx = new int[columns.size()];
        int k = 0;
        for (String c : columns.keySet()) sourceIdx[k++] = in.indexOf(c);
        kinds = kindList.toArray(new AggSpec.ColKind[0]);
        collectLists = lists;
        useCdist = cdist;
    }

    @Override
    public Schema schema() {
        return outSchema;
    }

    @Override
    public CloseableBatchIterator execute(ExecutionContext ctx) {
        return new Run(ctx);
    }

    private final class Run implements CloseableBatchIterator {
        private final CloseableBatchIterator inner;
        private final RowModel model;
        private final AppendedRows appender;
        private final int outCap;
        /** Batches with rows not yet handed on; the first from {@link #headFrom}. */
        private final ArrayDeque<RecordBatch> pending = new ArrayDeque<>();
        private int headFrom;
        /** The group of each row held, in order. */
        private int[] rowGroup = new int[1024];
        private int held;
        private final List<Group> groups = new ArrayList<>();
        private final Map<String, Integer> groupOf = new HashMap<>();
        private final StringBuilder key = new StringBuilder();
        private String chr;
        private int bin = Integer.MIN_VALUE;
        private RowModel.BatchBuilder builder;
        private int built;
        private final ArrayDeque<RecordBatch> ready = new ArrayDeque<>();
        private boolean done;

        Run(ExecutionContext ctx) {
            this.inner = input.execute(ctx);
            this.model = ctx.rowModel();
            CopyKernel copy = model.kernel(CopyKernel.class).orElse(null);
            this.appender = new AppendedRows(input.schema(), aggs.size(), copy);
            this.outCap = Math.max(1, ctx.defaultBatchSize());
        }

        @Override
        public boolean hasNext() {
            while (ready.isEmpty() && !done) {
                if (inner.hasNext()) {
                    take(inner.next());
                } else {
                    flush();
                    if (builder != null && built > 0) ready.add(build());
                    done = true;
                }
            }
            return !ready.isEmpty();
        }

        @Override
        public RecordBatch next() {
            if (!hasNext()) throw new NoSuchElementException();
            return ready.poll();
        }

        @Override
        public void close() {
            for (RecordBatch b : pending) b.close();
            pending.clear();
            for (RecordBatch b : ready) b.close();
            ready.clear();
            if (builder != null) {
                builder.close();
                builder = null;
            }
            inner.close();
        }

        private void take(RecordBatch b) {
            int n = b.rowCount();
            if (n == 0) {
                b.close();
                return;
            }
            pending.add(b);
            ColumnVector chroms = b.column(0);
            ColumnVector positions = b.column(1);
            for (int r = 0; r < n; r++) {
                int rowBin = mode == BinMode.NUMERIC ? (positions.getInt(r) - 1) / binSize : 0;
                boolean sameChr = mode == BinMode.GENOME
                        || (r > 0 ? chroms.compareString(r - 1, chroms, r) == 0 : chroms.getString(r).equals(chr));
                if (!sameChr || rowBin != bin) {
                    if (held > 0) flush();
                    if (mode != BinMode.GENOME && (!sameChr || chr == null)) chr = chroms.getString(r);
                    bin = rowBin;
                }
                if (r == n - 1 && mode != BinMode.GENOME) chr = chroms.getString(r);
                hold(b, r);
            }
        }

        private void hold(RecordBatch b, int r) {
            Group g;
            if (groupCols.length == 0) {
                if (groups.isEmpty()) groups.add(new Group());
                g = groups.get(0);
                if (held == rowGroup.length) rowGroup = Arrays.copyOf(rowGroup, held * 2);
                rowGroup[held++] = 0;
            } else {
                String k = keyOf(b, r);
                Integer i = groupOf.get(k);
                if (i == null) {
                    i = groups.size();
                    groups.add(new Group());
                    groupOf.put(k, i);
                }
                g = groups.get(i);
                if (held == rowGroup.length) rowGroup = Arrays.copyOf(rowGroup, held * 2);
                rowGroup[held++] = i;
            }
            g.accept(b, r);
        }

        private String keyOf(RecordBatch b, int r) {
            if (groupCols.length == 1) return RowNumberExec.text(b.column(groupCols[0]), r);
            key.setLength(0);
            for (int i = 0; i < groupCols.length; i++) {
                if (i > 0) key.append('\t');
                key.append(RowNumberExec.text(b.column(groupCols[i]), r));
            }
            return key.toString();
        }

        /** Hands on every row held, each with its group's aggregates, and starts a new bin. */
        private void flush() {
            for (Group g : groups) g.render();
            int k = 0;
            while (k < held) {
                RecordBatch b = pending.peek();
                int to = Math.min(b.rowCount(), headFrom + (held - k));
                for (int r = headFrom; r < to; r++) {
                    Group g = groups.get(rowGroup[k++]);
                    if (builder == null) {
                        builder = model.newBuilder(outSchema, outCap);
                        built = 0;
                    }
                    appender.write(builder, b, r, built++, g.cells, g.ends, aggs.size());
                    if (built == outCap) ready.add(build());
                }
                if (to == b.rowCount()) {
                    pending.poll().close();
                    headFrom = 0;
                } else {
                    headFrom = to;
                }
            }
            held = 0;
            groups.clear();
            groupOf.clear();
        }

        private RecordBatch build() {
            try (RowModel.BatchBuilder b = builder) {
                builder = null;
                rowsOut.addAndGet(built);
                return b.build(built);
            }
        }
    }

    /** One group's aggregates, as old gorpipe's StatHolder keeps them. */
    private final class Group {
        long allCount;
        Set<String> rows;
        final double[] sums = new double[kinds.length];
        final double[] sqSums = new double[kinds.length];
        final double[] fMin = new double[kinds.length];
        final double[] fMax = new double[kinds.length];
        final String[] aMin = new String[kinds.length];
        final String[] aMax = new String[kinds.length];
        final int[] ns = new int[kinds.length];
        final double[][] fList = new double[kinds.length][];
        final List<List<String>> aList = new ArrayList<>(kinds.length);
        byte[] cells;
        int[] ends;

        Group() {
            for (int i = 0; i < kinds.length; i++) aList.add(null);
            if (useCdist) rows = new HashSet<>();
        }

        void accept(RecordBatch b, int r) {
            allCount++;
            if (useCdist) rows.add(rowText(b, r));
            for (int i = 0; i < kinds.length; i++) {
                ColumnVector v = b.column(sourceIdx[i]);
                if (kinds[i] == AggSpec.ColKind.ANY) {
                    String s = RowNumberExec.text(v, r);
                    if (collectLists) {
                        if (aList.get(i) == null) aList.set(i, new ArrayList<>());
                        aList.get(i).add(s);
                    }
                    if (ns[i] == 0) {
                        aMin[i] = s;
                        aMax[i] = s;
                    } else {
                        if (s.compareTo(aMin[i]) < 0) aMin[i] = s;
                        if (s.compareTo(aMax[i]) > 0) aMax[i] = s;
                    }
                    ns[i]++;
                    continue;
                }
                double d = v.isNull(r) ? Double.NaN : AsciiDoubles.asOldGorpipe(v, r);
                if (Double.isNaN(d)) continue;
                if (collectLists) {
                    double[] l = fList[i];
                    if (l == null) l = fList[i] = new double[8];
                    else if (ns[i] == l.length) l = fList[i] = Arrays.copyOf(l, l.length * 2);
                    l[ns[i]] = d;
                }
                sums[i] += d;
                sqSums[i] += d * d;
                if (ns[i] == 0) {
                    fMin[i] = d;
                    fMax[i] = d;
                } else {
                    if (d < fMin[i]) fMin[i] = d;
                    if (d > fMax[i]) fMax[i] = d;
                }
                ns[i]++;
            }
        }

        private String rowText(RecordBatch b, int r) {
            StringBuilder sb = new StringBuilder();
            for (int c = 0; c < b.schema().size(); c++) {
                if (c > 0) sb.append('\t');
                sb.append(RowNumberExec.text(b.column(c), r));
            }
            return sb.toString();
        }

        /** Renders the aggregates as the cells added to each of the group's rows. */
        void render() {
            ByteText out = new ByteText();
            ends = new int[aggs.size()];
            for (int a = 0; a < aggs.size(); a++) {
                if (a > 0) out.tab();
                out.append(value(aggs.get(a), aggColumn[a]));
                ends[a] = out.length;
            }
            cells = out.bytes();
        }

        private String value(AggSpec spec, int i) {
            if (spec.fn() == AggFn.COUNT) return Long.toString(allCount);
            if (spec.fn() == AggFn.CDIST) return Integer.toString(rows.size());
            if (ns[i] == 0) return "";
            int n = ns[i];
            if (kinds[i] == AggSpec.ColKind.ANY) {
                List<String> values = aList.get(i);
                return switch (spec.fn()) {
                    case MIN -> aMin[i];
                    case MAX -> aMax[i];
                    case MED -> {
                        List<String> sorted = new ArrayList<>(values);
                        sorted.sort(null);
                        yield sorted.get(sorted.size() / 2);
                    }
                    case SET -> addWhile(new ArrayList<>(new TreeSet<>(values)));
                    case LIS -> addWhile(values);
                    case DIS -> Integer.toString(new HashSet<>(values).size());
                    default -> "";
                };
            }
            boolean integral = kinds[i] == AggSpec.ColKind.INT;
            double[] values = fList[i] == null ? null : Arrays.copyOf(fList[i], n);
            double mean = sums[i] / n;
            return switch (spec.fn()) {
                case MIN -> number(fMin[i], integral);
                case MAX -> number(fMax[i], integral);
                case MED -> {
                    Arrays.sort(values);
                    yield number(values[n / 2], integral);
                }
                case SET -> {
                    List<String> out = new ArrayList<>();
                    if (integral) {
                        long[] longs = new long[n];
                        for (int j = 0; j < n; j++) longs[j] = (long) values[j];
                        longs = Arrays.stream(longs).distinct().sorted().toArray();
                        for (long l : longs) out.add(Long.toString(l));
                    } else {
                        double[] distinct = distinct(values);
                        Arrays.sort(distinct);
                        for (double d : distinct) out.add(Double.toString(d));
                    }
                    yield addWhile(out);
                }
                case LIS -> {
                    List<String> out = new ArrayList<>(n);
                    for (double d : values) out.add(number(d, integral));
                    yield addWhile(out);
                }
                case DIS -> Integer.toString(distinct(values).length);
                case AVG -> Double.toString(mean);
                case STD -> Double.toString(Math.sqrt(sqSums[i] / n - mean * mean));
                case SUM -> number(sums[i], integral);
                default -> "";
            };
        }
    }

    private static String number(double d, boolean integral) {
        return integral ? Long.toString((long) d) : Double.toString(d);
    }

    /** The values once each, the first of equal ones kept: Scala's distinct, where 0.0 is -0.0. */
    private static double[] distinct(double[] values) {
        Map<Double, Double> seen = new LinkedHashMap<>();
        for (double d : values) seen.putIfAbsent(d == 0.0 ? 0.0 : d, d);
        double[] out = new double[seen.size()];
        int k = 0;
        for (double d : seen.values()) out[k++] = d;
        return out;
    }

    /**
     * The values joined by the separator while they fit in {@code setLen} characters, as old
     * gorpipe's StringUtilities.addWhile joins them: the first only if it fits on its own, and
     * then each next one while the whole stays within the length.
     */
    private String addWhile(List<String> values) {
        if (values.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        String current = values.get(0);
        long len = current.length();
        if (len <= setLen) sb.append(current);
        for (int i = 1; i < values.size(); i++) {
            current = values.get(i);
            len += sep.length() + current.length();
            if (len > setLen) break;
            sb.append(sep).append(current);
        }
        return sb.toString();
    }

    /** UTF-8 bytes appended a cell at a time. */
    private static final class ByteText {
        byte[] buf = new byte[64];
        int length;

        void tab() {
            ensure(1);
            buf[length++] = '\t';
        }

        void append(String s) {
            byte[] b = s.getBytes(StandardCharsets.UTF_8);
            ensure(b.length);
            System.arraycopy(b, 0, buf, length, b.length);
            length += b.length;
        }

        private void ensure(int more) {
            if (length + more > buf.length) buf = Arrays.copyOf(buf, Math.max(buf.length * 2, length + more));
        }

        byte[] bytes() {
            return Arrays.copyOf(buf, length);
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
        return "GrannoExec(" + (mode == BinMode.NUMERIC ? "bin=" + binSize : "bin=" + mode.name().toLowerCase())
                + ", gc=" + groupCols.length + ", aggs=" + aggs.size() + ")";
    }
}
