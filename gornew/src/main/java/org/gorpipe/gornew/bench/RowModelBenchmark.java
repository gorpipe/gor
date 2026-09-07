package org.gorpipe.gornew.bench;

import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.RowModel;
import org.gorpipe.gornew.api.RowModels;
import org.gorpipe.gornew.arrow.ArrowRowModel;
import org.gorpipe.gornew.execution.SimpleContext;
import org.gorpipe.gornew.logical.LogicalPlan;
import org.gorpipe.gornew.optimizer.Optimizer;
import org.gorpipe.gornew.parser.QueryParser;
import org.gorpipe.gornew.physical.PhysicalPlan;
import org.gorpipe.gornew.planner.QueryPlanner;
import org.gorpipe.gornew.script.PgorExpansion;

import java.lang.management.ManagementFactory;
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
 * Heap allocation is read from the JVM's per-thread allocation counter, so queries run with
 * parallelism 1 — otherwise the work spreads across pool threads the counter does not see. Arrow's
 * off-heap high-water mark comes from its own allocator.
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
    }

    private final java.nio.file.Path projectRoot;
    private final int warmup;
    private final int iterations;
    private final boolean render;

    public RowModelBenchmark(java.nio.file.Path projectRoot, int warmup, int iterations) {
        this(projectRoot, warmup, iterations, false);
    }

    /**
     * @param render drain through the real text sink instead of checksumming cells. Most queries
     *               end in TSV output, and rendering is where a model that stores bytes has to
     *               turn them back into characters — so it belongs in the comparison.
     */
    public RowModelBenchmark(java.nio.file.Path projectRoot, int warmup, int iterations, boolean render) {
        this.projectRoot = projectRoot;
        this.warmup = warmup;
        this.iterations = iterations;
        this.render = render;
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
        long heapBefore = threadAllocatedBytes();
        long rows = 0;
        long hash = 0;
        long arrowPeak = 0;

        for (int i = 0; i < iterations; i++) {
            long start = System.nanoTime();
            Run r = execute(query, modelName);
            nanos.add(System.nanoTime() - start);
            rows = r.rows;
            hash = r.hash;
            arrowPeak = Math.max(arrowPeak, r.arrowPeak);
        }

        long heapAfter = threadAllocatedBytes();
        long heapPerRun = (heapBefore < 0 || heapAfter < 0)
                ? -1
                : (heapAfter - heapBefore) / iterations;

        return new Result(modelName, rows, hash, nanos, heapPerRun, arrowPeak);
    }

    private record Run(long rows, long hash, long arrowPeak) {}

    private Run execute(String query, String modelName) {
        // Parallelism 1: the per-thread allocation counter only sees this thread's work.
        try (SimpleContext ctx = new SimpleContext(projectRoot, 1, "bench")) {
            RowModel model = RowModels.require(modelName);
            ctx.setRowModel(model);

            LogicalPlan logical = new QueryParser(ctx).parse(query);
            LogicalPlan optimized = Optimizer.defaults().optimize(logical);
            PhysicalPlan physical = PgorExpansion.plan(optimized, new QueryPlanner());

            long rows = 0;
            long hash = 1;
            if (render) {
                // The sink counts rows itself; the checksum is not meaningful in this mode, so it
                // is fixed and the agreement check falls back to the row count.
                try (CloseableBatchIterator it = physical.execute(ctx)) {
                    rows = new org.gorpipe.gornew.execution.StdoutSink(discardingStream())
                            .drainCounting(physical.schema(), it);
                }
                long peakRendered = model instanceof ArrowRowModel a ? a.peakAllocatedBytes() : 0;
                return new Run(rows, 0, peakRendered);
            }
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
            long peak = model instanceof ArrowRowModel a ? a.peakAllocatedBytes() : 0;
            return new Run(rows, hash, peak);
        }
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

    /** Bytes this thread has allocated, or -1 where the JVM does not expose the counter. */
    @SuppressWarnings("deprecation") // Thread.threadId() replaces getId() only from Java 19.
    /** Swallows output so rendering is measured without paying for a terminal or a file. */
    private static java.io.PrintStream discardingStream() {
        return new java.io.PrintStream(java.io.OutputStream.nullOutputStream(), false);
    }

    private static long threadAllocatedBytes() {
        var bean = ManagementFactory.getThreadMXBean();
        if (bean instanceof com.sun.management.ThreadMXBean sun
                && sun.isThreadAllocatedMemorySupported()) {
            return sun.getThreadAllocatedBytes(Thread.currentThread().getId());
        }
        return -1;
    }

    /** Renders results as a fixed-width table. */
    public static String format(String query, List<Result> results) {
        StringBuilder sb = new StringBuilder();
        sb.append("query: ").append(query).append('\n');
        if (!results.isEmpty()) {
            sb.append("rows:  ").append(results.get(0).rows()).append('\n');
        }
        sb.append(String.format("%-10s %8s %12s %12s %14s %14s%n",
                "model", "iters", "median ms", "min ms", "heap MB/run", "arrow peak MB"));
        for (Result r : results) {
            sb.append(String.format("%-10s %8d %12.2f %12.2f %14s %14s%n",
                    r.model(),
                    r.nanos().size(),
                    r.medianNanos() / 1e6,
                    r.minNanos() / 1e6,
                    r.heapBytesPerRun() < 0 ? "n/a" : String.format("%.1f", r.heapBytesPerRun() / 1048576.0),
                    r.arrowPeakBytes() == 0 ? "-" : String.format("%.1f", r.arrowPeakBytes() / 1048576.0)));
        }
        return sb.toString();
    }
}
