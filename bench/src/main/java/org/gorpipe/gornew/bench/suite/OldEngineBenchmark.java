package org.gorpipe.gornew.bench.suite;

import gorsat.process.CLIGorExecutionEngine;
import gorsat.process.PipeInstance;
import gorsat.process.PipeOptions;
import org.gorpipe.gornew.bench.ResourceMeter;
import org.gorpipe.gornew.bench.RowModelBenchmark;

import java.io.BufferedOutputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Measures the same query on the old engine, so the row models have something outside gornew to be
 * compared against.
 *
 * The old engine is driven exactly the way the command line drives it — {@link PipeOptions} and
 * {@link CLIGorExecutionEngine}, writing the header and rows to an output stream — so what is
 * measured is the engine as shipped and not a stripped-down harness of one. The stream is a file,
 * as gornew's models write theirs, and the rows are counted from it once the measuring is over.
 *
 * <h2>Cost</h2>
 * Measured with {@link ResourceMeter}, the same way the gornew models are, so the two engines'
 * figures are comparable. That matters more here than anywhere else: the old engine reads on a
 * {@code ReaderThread} that exits when the query does, and reading thread counters at the end of a
 * run missed nearly all of it — 100,000 rendered rows appeared to cost 0.3 MB. The meter samples
 * while the query runs, so an exiting thread still contributes what it used.
 *
 * Each run gets an empty cache directory of its own. Old gorpipe keeps what a PGOR partition, a
 * CREATE or a nested query produced in its cache directory, the system's temporary directory by
 * default, and answers the same query again from there: after the warm-up, every measured PGOR
 * read its partitions' results back instead of computing them, and appeared to cost a fifth of the
 * same query on one thread. The directory is made before and deleted after the measured window.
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
    public record Result(long rows, long outputHash, Path output,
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
    private final Path output;

    /** @param outputDir where the engine writes its text output, as {@code oldgor.txt} */
    public OldEngineBenchmark(Path projectRoot, int warmup, int iterations, Path outputDir) {
        this.projectRoot = projectRoot;
        this.warmup = warmup;
        this.iterations = iterations;
        try {
            Files.createDirectories(outputDir);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to create " + outputDir, e);
        }
        this.output = outputDir.resolve(MODEL + ".txt");
    }

    public Result run(String query) {
        return run(List.of(query));
    }

    /** Runs a group of queries as one measured unit, the way the gornew side does. */
    public Result run(List<String> queries) {
        for (int i = 0; i < warmup; i++) {
            Path cache = freshCache();
            executeAll(queries, cache);
            delete(cache);
        }
        List<Long> nanos = new ArrayList<>(iterations);
        List<Long> heap = new ArrayList<>(iterations);
        List<Long> cpu = new ArrayList<>(iterations);
        for (int i = 0; i < iterations; i++) {
            Path cache = freshCache();
            ResourceMeter meter = ResourceMeter.start();
            long start = System.nanoTime();
            executeAll(queries, cache);
            nanos.add(System.nanoTime() - start);
            ResourceMeter.Usage usage = meter.usage();
            meter.close();
            delete(cache);
            heap.add(usage.heapBytes());
            cpu.add(usage.cpuNanos());
        }
        // The check, once the measuring is over: what the last run wrote.
        long headers = queries.stream().filter(q -> !gorsat.Utilities.MacroUtilities.isLastCommandWrite(q)).count();
        return new Result(linesIn(output) - headers, RowModelBenchmark.hashOf(output), output, nanos, heap, cpu);
    }

    /** One iteration: every query, its output written to the file. */
    private void executeAll(List<String> queries, Path cache) {
        try (OutputStream file = new BufferedOutputStream(Files.newOutputStream(output), 1 << 16)) {
            // The engine closes the stream it writes to when a query finishes; the file stays open
            // for the next query of the iteration.
            OutputStream kept = new FilterOutputStream(file) {
                @Override public void write(byte[] b, int off, int len) throws IOException { out.write(b, off, len); }
                @Override public void close() throws IOException { flush(); }
            };
            for (String query : queries) {
                PipeOptions options = new PipeOptions();
                options.parseOptions(new String[]{query, "-gorroot", projectRoot.toAbsolutePath().toString(),
                        "-cachedir", cache.toString()});
                new CLIGorExecutionEngine(options, null, null, kept).execute();
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to write " + output, e);
        }
    }

    /** An empty cache directory for one run, beside the output. */
    private Path freshCache() {
        try {
            return Files.createTempDirectory(output.getParent(), "oldgor-cache");
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to create a cache directory in " + output.getParent(), e);
        }
    }

    private static void delete(Path dir) {
        try (var paths = Files.walk(dir)) {
            paths.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException e) {
                    throw new UncheckedIOException("Failed to delete " + p, e);
                }
            });
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to delete " + dir, e);
        }
    }

    /** The lines in a text output: a header for each query that writes text, then its rows. */
    private static long linesIn(Path file) {
        try (var lines = Files.lines(file)) {
            return lines.count();
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read " + file, e);
        }
    }
}
