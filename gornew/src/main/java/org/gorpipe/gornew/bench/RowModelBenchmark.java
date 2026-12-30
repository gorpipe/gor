package org.gorpipe.gornew.bench;

import org.gorpipe.gornew.api.CloseableBatchIterator;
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

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Runs one query under several row models and reports how long each took and how much it allocated.
 *
 * What is measured is a query as it is used: its output written out as text through the real
 * sink, to a file, or — for a query that ends in WRITE — the file it writes. Nothing the harness
 * does to check the answer is inside the measurement.
 *
 * The point is comparison, so once a model's runs are done the harness checks that the models
 * agree: their text output, read back from the files they wrote, must be the same bytes, and a
 * run fails loudly if it is not. A benchmark that silently compares different answers is worse
 * than no benchmark.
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
    public record Result(String model, long rows, long outputHash, Path output,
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
    private final int parallelism;
    private Path outputDir;
    private boolean temporary;

    public RowModelBenchmark(Path projectRoot, int warmup, int iterations) {
        this(projectRoot, warmup, iterations, 1, null);
    }

    /**
     * @param parallelism executor size for the query; allocation accounting no longer depends on
     *                    this being 1.
     * @param outputDir   where each model writes its text output, one file a model, overwritten by
     *                    every run; a temporary directory when null.
     */
    public RowModelBenchmark(Path projectRoot, int warmup, int iterations, int parallelism, Path outputDir) {
        this.projectRoot = projectRoot;
        this.warmup = warmup;
        this.iterations = iterations;
        this.parallelism = parallelism;
        this.outputDir = outputDir;
    }

    /** The file a model's text output goes to. */
    public Path outputFile(String modelName) {
        try {
            if (outputDir == null) {
                // Nobody asked to keep the output: it goes when the process does.
                outputDir = Files.createTempDirectory("gornew-bench");
                outputDir.toFile().deleteOnExit();
                temporary = true;
            }
            Files.createDirectories(outputDir);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to create " + outputDir, e);
        }
        Path file = outputDir.resolve(modelName + ".txt");
        if (temporary) file.toFile().deleteOnExit();
        return file;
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
            arrowPeak = Math.max(arrowPeak, r.arrowPeak);
        }

        // The check, once the measuring is over: what the last run wrote.
        Path output = outputFile(modelName);
        return new Result(modelName, rows, hashOf(output), output, nanos, heap, cpu, arrowPeak, offHeap);
    }

    /** A file's bytes, hashed. */
    public static long hashOf(Path file) {
        java.util.zip.CRC32C crc = new java.util.zip.CRC32C();
        long length = 0;
        try (java.io.InputStream in = Files.newInputStream(file)) {
            byte[] buf = new byte[1 << 16];
            for (int n; (n = in.read(buf)) > 0; ) {
                crc.update(buf, 0, n);
                length += n;
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read " + file, e);
        }
        return crc.getValue() * 31 + length;
    }

    private record Run(long rows, long arrowPeak, long heapBytes, long cpuNanos) {}

    /**
     * Runs every query of one iteration in a single session, writing their output to the model's
     * file, and reports what they cost together — the file written and closed included.
     *
     * One session because that is the situation being measured: a service answering lookups holds
     * its sources open across them.
     */
    private Run executeAll(List<String> queries, String modelName) {
        Path file = outputFile(modelName);
        ResourceMeter meter = ResourceMeter.start();
        long rows = 0;
        long peak = 0;
        try (PrintStream out = new PrintStream(new BufferedOutputStream(Files.newOutputStream(file), 1 << 16),
                     false, StandardCharsets.UTF_8);
             SimpleContext ctx = new SimpleContext(projectRoot, parallelism, QUERY_ID)) {
            RowModel model = RowModels.require(modelName);
            ctx.setRowModel(model);
            for (String query : queries) {
                rows += isScript(query) ? executeScript(query, ctx, out) : executePlan(query, ctx, out);
            }
            out.close();
            if (model instanceof ArrowRowModel a) peak = a.peakAllocatedBytes();
            ResourceMeter.Usage usage = meter.usage();
            return new Run(rows, peak, usage.heapBytes(), usage.cpuNanos());
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to write " + file, e);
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

    private long executeScript(String query, SimpleContext ctx, PrintStream out) {
        return new ScriptExecutor(ctx).runCounting(query, new StdoutSink(out));
    }

    private long executePlan(String query, SimpleContext ctx, PrintStream out) {
        try (OldEngine.Session old = OldEngine.sessionFor(ctx)) {
            LogicalPlan logical = OldEngine.parser(ctx, old).parse(query);
            LogicalPlan optimized = Optimizer.defaults().optimize(logical);
            return executePlan(PgorExpansion.plan(optimized, OldEngine.planner(old)), ctx, out,
                    StdoutSink.norContext(logical));
        }
    }

    /** Drains the plan through the real text sink, as the command line does. */
    private long executePlan(PhysicalPlan physical, SimpleContext ctx, PrintStream out, boolean nor) {
        try (CloseableBatchIterator it = physical.execute(ctx)) {
            return new StdoutSink(out)
                    .withNorHeader(nor)
                    .withRenderKernel(ctx.rowModel()
                            .kernel(org.gorpipe.gornew.api.kernels.RenderKernel.class)
                            .orElseGet(org.gorpipe.gornew.api.kernels.Kernels::genericRender))
                    .drainCounting(physical.schema(), it);
        }
    }

    /** A comparison across models is only meaningful if they produced the same rows. */
    private static void assertModelsAgree(List<Result> results) {
        if (results.size() < 2) return;
        Result first = results.get(0);
        for (Result other : results.subList(1, results.size())) {
            if (other.rows() != first.rows() || other.outputHash() != first.outputHash()) {
                throw new IllegalStateException("Row models disagree: " + first.model() + " wrote "
                        + first.rows() + " rows to " + first.output() + " but " + other.model()
                        + " wrote " + other.rows() + " rows to " + other.output());
            }
        }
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
