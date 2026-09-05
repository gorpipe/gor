package org.gorpipe.gornew.physical;

import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.DoubleColumn;
import org.gorpipe.gornew.api.ExecutionContext;
import org.gorpipe.gornew.api.IntColumn;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.api.StringColumn;
import org.gorpipe.gornew.logical.AggFn;
import org.gorpipe.gornew.logical.AggSpec;
import org.gorpipe.gornew.logical.BinMode;

import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.concurrent.atomic.AtomicLong;

public final class GroupWindowExec implements PhysicalPlan {
    private static final int WHOLE_BIN_STOP = 1_000_000_000;
    private static final String GENOME_KEY = "chrA";

    private final PhysicalPlan input;
    private final BinMode mode;
    private final int binSize;
    private final List<AggSpec> aggs;
    private final int[] aggSourceIdx;
    private final Schema outSchema;
    private final AtomicLong rowsOut = new AtomicLong();

    public GroupWindowExec(PhysicalPlan input, BinMode mode, int binSize, List<AggSpec> aggs, int[] aggSourceIdx, Schema outSchema) {
        this.input = input;
        this.mode = mode;
        this.binSize = binSize;
        this.aggs = List.copyOf(aggs);
        this.aggSourceIdx = aggSourceIdx.clone();
        this.outSchema = outSchema;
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
        CloseableBatchIterator inner = input.execute(ctx);

        List<String> chrOut = new ArrayList<>();
        List<Integer> binStart = new ArrayList<>();
        List<Integer> binStop = new ArrayList<>();
        List<Double>[] aggValuesArr = allocAggLists();
        List<Integer> counts = new ArrayList<>();

        String curChr = null;
        int curBin = -1;
        long curCount = 0;
        double[] curSum = new double[aggs.size()];
        double[] curMin = new double[aggs.size()];
        double[] curMax = new double[aggs.size()];
        boolean[] initialized = new boolean[aggs.size()];

        try (inner) {
            while (inner.hasNext()) {
                RecordBatch b = inner.next();
                int n = b.rowCount();
                ColumnVector chrCol = b.column(0);
                ColumnVector posCol = b.column(1);
                for (int r = 0; r < n; r++) {
                    String chr = chrCol.getString(r);
                    int pos = posCol.getInt(r);
                    String groupChr = mode == BinMode.GENOME ? GENOME_KEY : chr;
                    int bin = switch (mode) {
                        case NUMERIC -> (pos / binSize) * binSize;
                        case CHROM, GENOME -> 0;
                    };
                    if (curChr == null || !groupChr.equals(curChr) || bin != curBin) {
                        if (curChr != null) {
                            emit(chrOut, binStart, binStop, counts, aggValuesArr, curChr, curBin, curCount, curSum, curMin, curMax, initialized);
                        }
                        curChr = groupChr;
                        curBin = bin;
                        curCount = 0;
                        for (int a = 0; a < aggs.size(); a++) {
                            curSum[a] = 0;
                            curMin[a] = 0;
                            curMax[a] = 0;
                            initialized[a] = false;
                        }
                    }
                    curCount++;
                    for (int a = 0; a < aggs.size(); a++) {
                        if (aggs.get(a).fn() == AggFn.COUNT) continue;
                        ColumnVector sc = b.column(aggSourceIdx[a]);
                        if (sc.isNull(r)) continue;
                        double v = sc.getDouble(r);
                        if (!initialized[a]) {
                            curSum[a] = v;
                            curMin[a] = v;
                            curMax[a] = v;
                            initialized[a] = true;
                        } else {
                            curSum[a] += v;
                            if (v < curMin[a]) curMin[a] = v;
                            if (v > curMax[a]) curMax[a] = v;
                        }
                    }
                }
            }
            if (curChr != null) {
                emit(chrOut, binStart, binStop, counts, aggValuesArr, curChr, curBin, curCount, curSum, curMin, curMax, initialized);
            }
        }

        RecordBatch outBatch = buildBatch(chrOut, binStart, binStop, counts, aggValuesArr);
        rowsOut.addAndGet(outBatch.rowCount());
        return new SingleBatchIterator(outBatch);
    }

    @SuppressWarnings("unchecked")
    private List<Double>[] allocAggLists() {
        List<Double>[] arr = new List[aggs.size()];
        for (int i = 0; i < arr.length; i++) arr[i] = new ArrayList<>();
        return arr;
    }

    private void emit(List<String> chrs, List<Integer> starts, List<Integer> stops, List<Integer> counts, List<Double>[] aggVals,
                      String chr, int bin, long count, double[] sum, double[] min, double[] max, boolean[] init) {
        chrs.add(chr);
        starts.add(bin);
        stops.add(stopFor(bin));
        counts.add((int) count);
        for (int a = 0; a < aggs.size(); a++) {
            switch (aggs.get(a).fn()) {
                case COUNT -> aggVals[a].add((double) count);
                case SUM -> aggVals[a].add(init[a] ? sum[a] : 0.0);
                case MIN -> aggVals[a].add(init[a] ? min[a] : 0.0);
                case MAX -> aggVals[a].add(init[a] ? max[a] : 0.0);
            }
        }
    }

    private int stopFor(int bin) {
        return switch (mode) {
            case NUMERIC -> bin + binSize;
            case CHROM, GENOME -> WHOLE_BIN_STOP;
        };
    }

    private RecordBatch buildBatch(List<String> chrs, List<Integer> starts, List<Integer> stops, List<Integer> counts, List<Double>[] aggVals) {
        int n = chrs.size();
        List<ColumnVector> cols = new ArrayList<>(outSchema.size());
        cols.add(new StringColumn(chrs.toArray(new String[0])));
        int[] startsArr = new int[n];
        int[] stopsArr = new int[n];
        for (int i = 0; i < n; i++) {
            startsArr[i] = starts.get(i);
            stopsArr[i] = stops.get(i);
        }
        cols.add(new IntColumn(startsArr));
        cols.add(new IntColumn(stopsArr));
        for (int a = 0; a < aggs.size(); a++) {
            AggSpec spec = aggs.get(a);
            DataType t = outSchema.field(3 + a).type();
            if (t == DataType.INT) {
                int[] arr = new int[n];
                for (int i = 0; i < n; i++) arr[i] = (int) (double) aggVals[a].get(i);
                cols.add(new IntColumn(arr));
            } else {
                double[] arr = new double[n];
                for (int i = 0; i < n; i++) arr[i] = aggVals[a].get(i);
                cols.add(new DoubleColumn(arr));
            }
        }
        return new RecordBatch(outSchema, cols, n);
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
        return "GroupWindowExec(bin=" + binDesc + ", aggs=" + aggs.size() + ")";
    }
}
