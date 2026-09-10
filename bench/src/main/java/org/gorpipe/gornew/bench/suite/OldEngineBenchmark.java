package org.gorpipe.gornew.bench.suite;

import gorsat.process.CLISessionFactory;
import gorsat.process.PipeInstance;
import gorsat.process.PipeOptions;
import org.gorpipe.gor.model.GenomicIterator;
import org.gorpipe.gor.model.Row;
import org.gorpipe.gor.session.GorContext;
import org.gorpipe.gornew.bench.ResourceMeter;

import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Measures the same query on the old engine, so the row models have something outside gornew to be
 * compared against.
 *
 * The old engine is driven exactly the way the command line drives it — {@link PipeOptions},
 * {@link CLISessionFactory}, {@link PipeInstance} — so what is measured is the engine as shipped
 * and not a stripped-down harness of one.
 *
 * <h2>What "the old row model" costs</h2>
 * An old row is a text line with column offsets, so reading a cell means materializing it. The
 * non-render path here reads every cell through {@link Row#colAsString}, which is the old model's
 * own cell accessor and therefore the honest counterpart to gornew reading a typed column vector.
 * The render path drains the rendered lines the engine hands out, which is what the command line
 * does.
 *
 * <h2>Cost</h2>
 * Measured with {@link ResourceMeter}, the same way the gornew models are, so the two engines'
 * figures are comparable. That matters more here than anywhere else: the old engine reads on a
 * {@code ReaderThread} that exits when the query does, and reading thread counters at the end of a
 * run missed nearly all of it — 100,000 rendered rows appeared to cost 0.3 MB. The meter samples
 * while the query runs, so an exiting thread still contributes what it used.
 *
 * The reader thread is also why CPU time is worth having beside wall time here: the old engine
 * overlaps reading with consuming, so its CPU total exceeds its wall clock even on a query that
 * looks single-threaded.
 */
public final class OldEngineBenchmark {

    static {
        // Registers pipe commands, input sources and macros. Idempotent, and synchronized inside
        // the engine.
        PipeInstance.initialize();
    }

    /**
     * What the old engine did with one query, per iteration.
     *
     * Mirrors {@link org.gorpipe.gornew.bench.RowModelBenchmark.Result}, including that the
     * allocation figure is the minimum across iterations rather than the mean.
     */
    public record Result(long rows, long outputHash,
                         List<Long> nanos, List<Long> heapBytes, List<Long> cpuNanos) {

        public long medianNanos() {
            return median(nanos);
        }

        public long minNanos() {
            return min(nanos);
        }

        public long maxNanos() {
            return max(nanos);
        }

        public double spreadPercent() {
            long min = minNanos();
            return min == 0 ? 0 : (maxNanos() - min) * 100.0 / min;
        }

        public long heapBytesPerRun() {
            return known(heapBytes) ? min(heapBytes) : -1;
        }

        public double heapSpreadPercent() {
            if (!known(heapBytes)) return 0;
            long min = min(heapBytes);
            return min == 0 ? 0 : (max(heapBytes) - min) * 100.0 / min;
        }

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

    /** The name this model is reported under. */
    public static final String MODEL = "oldgor";

    private final Path projectRoot;
    private final int warmup;
    private final int iterations;
    private final boolean render;

    public OldEngineBenchmark(Path projectRoot, int warmup, int iterations, boolean render) {
        this.projectRoot = projectRoot;
        this.warmup = warmup;
        this.iterations = iterations;
        this.render = render;
    }

    public Result run(String query) {
        return run(List.of(query));
    }

    /** Runs a group of queries as one measured unit, the way the gornew side does. */
    public Result run(List<String> queries) {
        for (int i = 0; i < warmup; i++) {
            for (String query : queries) execute(query);
        }
        List<Long> nanos = new ArrayList<>(iterations);
        List<Long> heap = new ArrayList<>(iterations);
        List<Long> cpu = new ArrayList<>(iterations);
        long rows = 0;
        long hash = 0;
        for (int i = 0; i < iterations; i++) {
            ResourceMeter meter = ResourceMeter.start();
            long start = System.nanoTime();
            long iterationRows = 0;
            long iterationHash = 1;
            for (String query : queries) {
                Run r = execute(query);
                iterationRows += r.rows;
                iterationHash = iterationHash * 31 + r.hash;
            }
            Run r = new Run(iterationRows, iterationHash);
            nanos.add(System.nanoTime() - start);
            ResourceMeter.Usage usage = meter.usage();
            meter.close();
            heap.add(usage.heapBytes());
            cpu.add(usage.cpuNanos());
            rows = r.rows;
            hash = r.hash;
        }
        return new Result(rows, hash, nanos, heap, cpu);
    }

    private record Run(long rows, long hash) {}

    private Run execute(String query) {
        PipeOptions options = new PipeOptions();
        options.parseOptions(new String[]{query, "-gorroot", projectRoot.toAbsolutePath().toString()});
        try (PipeInstance pipe = new PipeInstance(
                new GorContext(new CLISessionFactory(options, null).create()))) {
            pipe.subProcessArguments(options.query(), false, null, false, false, "");
            return render ? drainText(pipe) : drainRows(pipe);
        }
    }

    /** The command line's path: the engine hands out one rendered line per row. */
    private static Run drainText(PipeInstance pipe) {
        PrintStream out = new PrintStream(OutputStream.nullOutputStream(), false);
        long rows = 0;
        while (pipe.hasNext()) {
            out.println(pipe.next());
            rows++;
        }
        return new Run(rows, 0);
    }

    /**
     * Reads every cell of every row through the old model's own accessor.
     *
     * Hashing the characters rather than the String keeps the harness from allocating on top of
     * whatever {@code colAsString} allocates, so the number reflects the engine's cost and not the
     * measurement's.
     */
    private static Run drainRows(PipeInstance pipe) {
        GenomicIterator it = pipe.getIterator();
        long rows = 0;
        long hash = 1;
        while (it.hasNext()) {
            Row r = it.next();
            int ncols = r.numCols();
            for (int c = 0; c < ncols; c++) {
                hash = hash * 31 + hashOf(r.colAsString(c));
            }
            rows++;
        }
        return new Run(rows, hash);
    }

    private static int hashOf(CharSequence cs) {
        if (cs == null) return 0;
        int h = 0;
        for (int i = 0; i < cs.length(); i++) h = 31 * h + cs.charAt(i);
        return h;
    }

}
