package org.gorpipe.gornew.bench;

import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.RowModel;
import org.gorpipe.gornew.api.RowModels;
import org.gorpipe.gornew.arrow.ArrowRowModel;
import org.gorpipe.gornew.execution.SimpleContext;
import org.gorpipe.gornew.execution.StdoutSink;
import org.gorpipe.gornew.logical.LogicalPlan;
import org.gorpipe.gornew.optimizer.Optimizer;
import org.gorpipe.gornew.physical.PhysicalPlan;
import org.gorpipe.gornew.planner.OldEngine;
import org.gorpipe.gornew.script.PgorExpansion;
import org.gorpipe.gornew.script.ScriptExecutor;

import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Runs one query under several row models and reports how long each took and how much it allocated.
 *
 * The point is comparison, so the harness also checks that the models agree: it hashes the rows
 * each produces and fails loudly if they differ. A benchmark that silently compares different
 * answers is worse than no benchmark.
 *
 * <h2>Cost</h2>
 * Every iteration is measured for wall time, heap allocated and CPU time, the last two with
 * {@link ResourceMeter}, which samples every thread while the query runs. That covers the executor
 * pool, so a query spread over threads — PGOR — is accounted for in full. CPU next to wall time is
 * what shows whether a parallel query is actually using its threads or just waiting.
 *
 * The reported allocation is the <em>minimum</em> across iterations, not the mean. The meter cannot
 * tell the query's threads from a background thread another case left running, and contamination
 * only ever adds, so the smallest observation is the closest to the query's own cost. The spread is
 * reported next to it, so contamination is visible rather than silently averaged in.
 *
 * <h2>Timing</h2>
 * Every iteration's time is kept and the spread is reported alongside the median, because on some
 * queries — sort above all — GC makes the spread wider than anything being measured. A single
 * median would hide that.
 */
public final class RowModelBenchmark {

    /** What one model did with one query, per iteration. */
    public record Result(String model, long rows, long outputHash,
                         List<Long> nanos, List<Long> heapBytes, List<Long> cpuNanos,
                         long arrowPeakBytes, List<Long> offHeapBytes) {

        /**
         * Off-heap bytes allocated by one run — Arrow's buffers, which the heap figure does not
         * see — the minimum observed, as for the heap. Zero for a run that allocated none.
         */
        public long offHeapBytesPerRun() {
            return offHeapBytes.isEmpty() ? 0 : min(offHeapBytes);
        }

        public long medianNanos() {
            return median(nanos);
        }

        public long minNanos() {
            return min(nanos);
        }

        public long maxNanos() {
            return max(nanos);
        }

        /** How far the slowest run was above the fastest, as a percentage. */
        public double spreadPercent() {
            long min = minNanos();
            return min == 0 ? 0 : (maxNanos() - min) * 100.0 / min;
        }

        /**
         * Heap allocated by one run: the minimum observed, because an unrelated thread active
         * during a measurement can only inflate it.
         */
        public long heapBytesPerRun() {
            return known(heapBytes) ? min(heapBytes) : -1;
        }

        /** How much the allocation figures varied, which is how contamination shows itself. */
        public double heapSpreadPercent() {
            if (!known(heapBytes)) return 0;
            long min = min(heapBytes);
            return min == 0 ? 0 : (max(heapBytes) - min) * 100.0 / min;
        }

        /** CPU time one run burned across all its threads; the median. */
        public long cpuNanosPerRun() {
            return known(cpuNanos) ? median(cpuNanos) : -1;
        }

        private static boolean known(List<Long> values) {
            return !values.isEmpty() && values.stream().noneMatch(v -> v < 0);
        }

        private static long median(List<Long> values) {
            List<Long> sorted = new ArrayList<>(values);
            sorted.sort(Comparator.naturalOrder());
            return sorted.get(sorted.size() / 2);
        }

        private static long min(List<Long> values) {
            return values.stream().mapToLong(Long::longValue).min().orElse(0);
        }

        private static long max(List<Long> values) {
            return values.stream().mapToLong(Long::longValue).max().orElse(0);
        }
    }

    private final Path projectRoot;
    private final int warmup;
    private final int iterations;
    private final boolean render;
    private final int parallelism;

    public RowModelBenchmark(Path projectRoot, int warmup, int iterations) {
        this(projectRoot, warmup, iterations, false, 1);
    }

    public RowModelBenchmark(Path projectRoot, int warmup, int iterations, boolean render) {
        this(projectRoot, warmup, iterations, render, 1);
    }

    /**
     * @param render      drain through the real text sink instead of checksumming cells. Most
     *                    queries end in TSV output, and rendering is where a model that stores
     *                    bytes has to turn them back into characters.
     * @param parallelism executor size for the query; allocation accounting no longer depends on
     *                    this being 1.
     */
    public RowModelBenchmark(Path projectRoot, int warmup, int iterations, boolean render, int parallelism) {
        this.projectRoot = projectRoot;
        this.warmup = warmup;
        this.iterations = iterations;
        this.render = render;
        this.parallelism = parallelism;
    }

    /** Benchmarks {@code query} under each named model, in order. */
    public List<Result> run(String query, List<String> modelNames) {
        return run(List.of(query), modelNames);
    }

    /**
     * Benchmarks a group of queries as one unit of work, under each named model.
     *
     * A list is how a workload of repeated lookups is measured: every query runs inside one
     * measured iteration and inside one session, so what is timed is the whole set of them rather
     * than one in isolation.
     */
    public List<Result> run(List<String> queries, List<String> modelNames) {
        List<Result> results = new ArrayList<>(modelNames.size());
        for (String name : modelNames) {
            results.add(runOne(queries, name));
        }
        assertModelsAgree(results);
        return results;
    }

    private Result runOne(List<String> queries, String modelName) {
        for (int i = 0; i < warmup; i++) {
            executeAll(queries, modelName);
        }

        List<Long> nanos = new ArrayList<>(iterations);
        List<Long> heap = new ArrayList<>(iterations);
        List<Long> cpu = new ArrayList<>(iterations);
        List<Long> offHeap = new ArrayList<>(iterations);
        long rows = 0;
        long hash = 0;
        long arrowPeak = 0;

        for (int i = 0; i < iterations; i++) {
            long offHeapBefore = org.gorpipe.gornew.arrow.ArrowMemory.allocatedBytes();
            long start = System.nanoTime();
            Run r = executeAll(queries, modelName);
            nanos.add(System.nanoTime() - start);
            offHeap.add(org.gorpipe.gornew.arrow.ArrowMemory.allocatedBytes() - offHeapBefore);
            heap.add(r.heapBytes);
            cpu.add(r.cpuNanos);
            rows = r.rows;
            hash = r.hash;
            arrowPeak = Math.max(arrowPeak, r.arrowPeak);
        }

        return new Result(modelName, rows, hash, nanos, heap, cpu, arrowPeak, offHeap);
    }

    private record Run(long rows, long hash, long arrowPeak, long heapBytes, long cpuNanos) {}

    /**
     * Runs every query of one iteration in a single session, and reports what they cost together.
     *
     * One session because that is the situation being measured: a service answering lookups holds
     * its sources open across them.
     */
    private Run executeAll(List<String> queries, String modelName) {
        if (queries.size() == 1) return execute(queries.get(0), modelName);
        ResourceMeter meter = ResourceMeter.start();
        long rows = 0;
        long hash = 1;
        long peak = 0;
        try (SimpleContext ctx = new SimpleContext(projectRoot, parallelism, QUERY_ID)) {
            RowModel model = RowModels.require(modelName);
            ctx.setRowModel(model);
            for (String query : queries) {
                rows += isScript(query) ? executeScript(query, ctx) : executePlan(query, ctx);
                hash = hash * 31 + lastHash;
            }
            if (model instanceof ArrowRowModel a) peak = a.peakAllocatedBytes();
            ResourceMeter.Usage usage = meter.usage();
            return new Run(rows, hash, peak, usage.heapBytes(), usage.cpuNanos());
        } finally {
            meter.close();
        }
    }

    private Run execute(String query, String modelName) {
        ResourceMeter meter = ResourceMeter.start();
        try (SimpleContext ctx = new SimpleContext(projectRoot, parallelism, QUERY_ID)) {
            RowModel model = RowModels.require(modelName);
            ctx.setRowModel(model);

            long rows = isScript(query)
                    ? executeScript(query, ctx)
                    : executePlan(query, ctx);
            long hash = isScript(query) ? 0 : lastHash;
            long peak = model instanceof ArrowRowModel a ? a.peakAllocatedBytes() : 0;
            ResourceMeter.Usage usage = meter.usage();
            return new Run(rows, hash, peak, usage.heapBytes(), usage.cpuNanos());
        } finally {
            meter.close();
        }
    }

    private static final String QUERY_ID = "bench";

    /**
     * A script — anything with a CREATE or more than one statement — goes through ScriptExecutor,
     * so materialized CREATE blocks and their cache are part of what is measured.
     */
    private static boolean isScript(String query) {
        String lower = query.toLowerCase();
        return lower.contains("create ") || query.contains(";");
    }

    private long executeScript(String query, SimpleContext ctx) {
        return new ScriptExecutor(ctx).runCounting(query, new StdoutSink(discardingStream()));
    }

    private long lastHash;

    private long executePlan(String query, SimpleContext ctx) {
        try (OldEngine.Session old = OldEngine.sessionFor(ctx)) {
            LogicalPlan logical = OldEngine.parser(ctx, old).parse(query);
            LogicalPlan optimized = Optimizer.defaults().optimize(logical);
            return executePlan(PgorExpansion.plan(optimized, OldEngine.planner(old)), ctx);
        }
    }

    private long executePlan(PhysicalPlan physical, SimpleContext ctx) {

        if (render) {
            try (CloseableBatchIterator it = physical.execute(ctx)) {
                lastHash = 0;
                return new StdoutSink(discardingStream())
                        .withRenderKernel(ctx.rowModel()
                                .kernel(org.gorpipe.gornew.api.kernels.RenderKernel.class)
                                .orElseGet(org.gorpipe.gornew.api.kernels.Kernels::genericRender))
                        .drainCounting(physical.schema(), it);
            }
        }

        long rows = 0;
        long hash = 1;
        StringBuilder scratch = new StringBuilder();
        try (CloseableBatchIterator it = physical.execute(ctx)) {
            while (it.hasNext()) {
                try (RecordBatch b = it.next()) {
                    // Columns and their types once a batch, as a sink takes them: the cost being
                    // measured is reading the cells, not finding them.
                    int ncols = b.schema().size();
                    ColumnVector[] cols = new ColumnVector[ncols];
                    DataType[] types = new DataType[ncols];
                    for (int c = 0; c < ncols; c++) {
                        cols[c] = b.column(c);
                        types[c] = b.schema().field(c).type();
                    }
                    for (int r = 0; r < b.rowCount(); r++) {
                        for (int c = 0; c < ncols; c++) {
                            hash = hash * 31 + cellHash(cols[c], types[c], r, scratch);
                        }
                        rows++;
                    }
                }
            }
        }
        lastHash = hash;
        return rows;
    }

    /**
     * Hashes one cell through the accessor matching its declared type.
     *
     * Reading every column as a String would have the harness allocate one String per value, which
     * for a model that stores bytes or shares one character array is a cost the harness invented
     * rather than one the query paid — and it would swamp the difference being measured. Text goes
     * through appendTo into a reused builder instead, which is what an output sink does, so every
     * model is read the way it expects to be read.
     */
    private static long cellHash(ColumnVector v, DataType type, int row, StringBuilder scratch) {
        if (v.isNull(row)) return 0;
        return switch (type) {
            case STRING -> {
                scratch.setLength(0);
                v.appendTo(scratch, row);
                long h = 1;
                for (int i = 0; i < scratch.length(); i++) h = h * 31 + scratch.charAt(i);
                yield h;
            }
            case INT -> v.getInt(row);
            case LONG -> v.getLong(row);
            case DOUBLE -> Double.doubleToLongBits(v.getDouble(row));
            case BOOLEAN -> v.getBoolean(row) ? 1 : 2;
        };
    }

    /** A comparison across models is only meaningful if they produced the same rows. */
    private static void assertModelsAgree(List<Result> results) {
        if (results.size() < 2) return;
        Result first = results.get(0);
        for (Result other : results.subList(1, results.size())) {
            if (other.rows() != first.rows() || other.outputHash() != first.outputHash()) {
                throw new IllegalStateException("Row models disagree: " + first.model() + " produced "
                        + first.rows() + " rows (hash " + first.outputHash() + ") but " + other.model()
                        + " produced " + other.rows() + " rows (hash " + other.outputHash() + ")");
            }
        }
    }

    /** Swallows output so rendering is measured without paying for a terminal or a file. */
    private static PrintStream discardingStream() {
        return new PrintStream(OutputStream.nullOutputStream(), false);
    }

    /** Renders results as a fixed-width table. */
    public static String format(String query, List<Result> results) {
        StringBuilder sb = new StringBuilder();
        sb.append("query: ").append(query).append('\n');
        if (!results.isEmpty()) {
            sb.append("rows:  ").append(results.get(0).rows()).append('\n');
        }
        sb.append(String.format("%-10s %6s %11s %11s %8s %10s %11s %8s %13s %15s%n",
                "model", "iters", "median ms", "min ms", "spread",
                "cpu ms", "heap MB/run", "heap +/-", "arrow peak MB", "off-heap MB/run"));
        for (Result r : results) {
            sb.append(String.format("%-10s %6d %11.2f %11.2f %7.0f%% %10s %11s %7.0f%% %13s %15s%n",
                    r.model(),
                    r.nanos().size(),
                    r.medianNanos() / 1e6,
                    r.minNanos() / 1e6,
                    r.spreadPercent(),
                    r.cpuNanosPerRun() < 0 ? "n/a" : String.format("%.1f", r.cpuNanosPerRun() / 1e6),
                    r.heapBytesPerRun() < 0 ? "n/a" : String.format("%.1f", r.heapBytesPerRun() / 1048576.0),
                    r.heapSpreadPercent(),
                    r.arrowPeakBytes() == 0 ? "-" : String.format("%.1f", r.arrowPeakBytes() / 1048576.0),
                    r.offHeapBytesPerRun() == 0 ? "-" : String.format("%.1f", r.offHeapBytesPerRun() / 1048576.0)));
        }
        return sb.toString();
    }
}
