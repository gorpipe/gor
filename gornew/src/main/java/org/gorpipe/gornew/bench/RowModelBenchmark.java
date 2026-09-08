package org.gorpipe.gornew.bench;

import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.RowModel;
import org.gorpipe.gornew.api.RowModels;
import org.gorpipe.gornew.arrow.ArrowRowModel;
import org.gorpipe.gornew.execution.SimpleContext;
import org.gorpipe.gornew.execution.StdoutSink;
import org.gorpipe.gornew.logical.LogicalPlan;
import org.gorpipe.gornew.optimizer.Optimizer;
import org.gorpipe.gornew.parser.QueryParser;
import org.gorpipe.gornew.physical.PhysicalPlan;
import org.gorpipe.gornew.planner.QueryPlanner;
import org.gorpipe.gornew.script.PgorExpansion;
import org.gorpipe.gornew.script.ScriptExecutor;

import java.io.OutputStream;
import java.io.PrintStream;
import java.lang.management.ManagementFactory;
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
 * <h2>Allocation</h2>
 * Heap allocation is summed over the calling thread and the query's executor threads, so a query
 * that spreads work over the pool is accounted for in full and PGOR can be measured. The JVM-wide
 * cumulative counter would be simpler, but {@code getTotalThreadAllocatedBytes} only exists from
 * JDK 21 and this project targets 17 — so the pool threads are read individually, while they are
 * still alive, before the context that owns them is closed.
 *
 * <h2>Timing</h2>
 * Every iteration's time is kept and the spread is reported alongside the median, because on some
 * queries — sort above all — GC makes the spread wider than anything being measured. A single
 * median would hide that.
 */
public final class RowModelBenchmark {

    /** What one model did with one query. */
    public record Result(String model, long rows, long outputHash,
                         List<Long> nanos, long heapBytesPerRun, long arrowPeakBytes) {

        public long medianNanos() {
            List<Long> sorted = new ArrayList<>(nanos);
            sorted.sort(Comparator.naturalOrder());
            return sorted.get(sorted.size() / 2);
        }

        public long minNanos() {
            return nanos.stream().mapToLong(Long::longValue).min().orElse(0);
        }

        public long maxNanos() {
            return nanos.stream().mapToLong(Long::longValue).max().orElse(0);
        }

        /** How far the slowest run was above the fastest, as a percentage. */
        public double spreadPercent() {
            long min = minNanos();
            return min == 0 ? 0 : (maxNanos() - min) * 100.0 / min;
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
        List<Result> results = new ArrayList<>(modelNames.size());
        for (String name : modelNames) {
            results.add(runOne(query, name));
        }
        assertModelsAgree(results);
        return results;
    }

    private Result runOne(String query, String modelName) {
        for (int i = 0; i < warmup; i++) {
            execute(query, modelName);
        }

        List<Long> nanos = new ArrayList<>(iterations);
        long rows = 0;
        long hash = 0;
        long arrowPeak = 0;
        long heapTotal = 0;
        boolean heapKnown = true;

        for (int i = 0; i < iterations; i++) {
            long start = System.nanoTime();
            Run r = execute(query, modelName);
            nanos.add(System.nanoTime() - start);
            rows = r.rows;
            hash = r.hash;
            arrowPeak = Math.max(arrowPeak, r.arrowPeak);
            if (r.heapBytes < 0) heapKnown = false;
            else heapTotal += r.heapBytes;
        }

        return new Result(modelName, rows, hash, nanos,
                heapKnown ? heapTotal / iterations : -1, arrowPeak);
    }

    private record Run(long rows, long hash, long arrowPeak, long heapBytes) {}

    private Run execute(String query, String modelName) {
        long mainBefore = threadAllocatedBytes(Thread.currentThread().getId());
        try (SimpleContext ctx = new SimpleContext(projectRoot, parallelism, QUERY_ID)) {
            RowModel model = RowModels.require(modelName);
            ctx.setRowModel(model);

            long rows = isScript(query)
                    ? executeScript(query, ctx)
                    : executePlan(query, ctx);
            long hash = isScript(query) ? 0 : lastHash;
            long peak = model instanceof ArrowRowModel a ? a.peakAllocatedBytes() : 0;

            // Read the pool threads before the context closes and they exit. Each iteration gets a
            // fresh context, so their counters start at zero and their totals are this run's.
            long mainAfter = threadAllocatedBytes(Thread.currentThread().getId());
            long heap = (mainBefore < 0 || mainAfter < 0)
                    ? -1
                    : (mainAfter - mainBefore) + poolAllocatedBytes();
            return new Run(rows, hash, peak, heap);
        }
    }

    /** Query id, which also names the executor threads this harness has to find. */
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
        LogicalPlan logical = new QueryParser(ctx).parse(query);
        LogicalPlan optimized = Optimizer.defaults().optimize(logical);
        PhysicalPlan physical = PgorExpansion.plan(optimized, new QueryPlanner());

        if (render) {
            try (CloseableBatchIterator it = physical.execute(ctx)) {
                lastHash = 0;
                return new StdoutSink(discardingStream()).drainCounting(physical.schema(), it);
            }
        }

        long rows = 0;
        long hash = 1;
        try (CloseableBatchIterator it = physical.execute(ctx)) {
            while (it.hasNext()) {
                try (RecordBatch b = it.next()) {
                    int ncols = b.schema().size();
                    for (int r = 0; r < b.rowCount(); r++) {
                        for (int c = 0; c < ncols; c++) {
                            hash = hash * 31 + cellHash(b, c, r);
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
     * for a model storing bytes rather than Strings is a cost the harness invented rather than one
     * the query paid — it would swamp the difference being measured. Only STRING columns go through
     * getString.
     */
    private static long cellHash(RecordBatch b, int col, int row) {
        ColumnVector v = b.column(col);
        if (v.isNull(row)) return 0;
        return switch (b.schema().field(col).type()) {
            case STRING -> v.getString(row).hashCode();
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

    @SuppressWarnings("deprecation") // Thread.threadId() replaces getId() only from Java 19.
    private static long threadAllocatedBytes(long threadId) {
        var bean = ManagementFactory.getThreadMXBean();
        if (bean instanceof com.sun.management.ThreadMXBean sun
                && sun.isThreadAllocatedMemorySupported()) {
            long v = sun.getThreadAllocatedBytes(threadId);
            return v < 0 ? -1 : v;
        }
        return -1;
    }

    /**
     * Bytes allocated by the query's executor threads, found by the name SimpleContext gives them.
     *
     * Matching on a thread name is not pretty, but the alternative on JDK 17 is to leave pool
     * allocation out of the numbers entirely — which is what pinned earlier runs to parallelism 1.
     */
    private static long poolAllocatedBytes() {
        var bean = ManagementFactory.getThreadMXBean();
        if (!(bean instanceof com.sun.management.ThreadMXBean sun)
                || !sun.isThreadAllocatedMemorySupported()) {
            return 0;
        }
        String prefix = "gornew-" + QUERY_ID + "-";
        long total = 0;
        for (var entry : Thread.getAllStackTraces().keySet()) {
            if (entry.getName().startsWith(prefix)) {
                long v = sun.getThreadAllocatedBytes(entry.getId());
                if (v > 0) total += v;
            }
        }
        return total;
    }

    /** Renders results as a fixed-width table. */
    public static String format(String query, List<Result> results) {
        StringBuilder sb = new StringBuilder();
        sb.append("query: ").append(query).append('\n');
        if (!results.isEmpty()) {
            sb.append("rows:  ").append(results.get(0).rows()).append('\n');
        }
        sb.append(String.format("%-10s %6s %11s %11s %8s %13s %13s%n",
                "model", "iters", "median ms", "min ms", "spread", "heap MB/run", "arrow peak MB"));
        for (Result r : results) {
            sb.append(String.format("%-10s %6d %11.2f %11.2f %7.0f%% %13s %13s%n",
                    r.model(),
                    r.nanos().size(),
                    r.medianNanos() / 1e6,
                    r.minNanos() / 1e6,
                    r.spreadPercent(),
                    r.heapBytesPerRun() < 0 ? "n/a" : String.format("%.1f", r.heapBytesPerRun() / 1048576.0),
                    r.arrowPeakBytes() == 0 ? "-" : String.format("%.1f", r.arrowPeakBytes() / 1048576.0)));
        }
        return sb.toString();
    }
}
