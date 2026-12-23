package org.gorpipe.gornew.bench.suite;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.List;

/**
 * Where the suite reads and writes, and how hard it runs.
 *
 * Everything is overridable with a {@code -Dbench.*} property so a run can be made cheap without
 * editing the corpus: {@code ./gradlew :bench:run -Dbench.rows=20000 -Dbench.iterations=3}. The
 * data directory is named after the row count, so runs at different sizes do not overwrite each
 * other's fixtures.
 */
public record BenchConfig(Path casesDir, Path baselineDir, Path dataDir,
                          int rows, int warmup, int iterations, double tolerance,
                          long floorBytes, List<String> only, String view, String output,
                          boolean timingTier, double cpuTolerance, double cpuFloorMillis) {

    /** The rows the timing tier runs at: enough that a query takes long enough to time. */
    public static final int TIMING_ROWS = 1_000_000;
    /** The shapes and formats the timing tier runs a case over, of those it names. */
    public static final List<String> TIMING_SHAPES = List.of("uniform", "wide", "buckets");
    public static final List<String> TIMING_FORMATS = List.of("gor", "gorz");

    public static BenchConfig fromProperties() {
        Path project = Paths.get("").toAbsolutePath();
        // -Dbench.tier=timing: the cases marked timing, at a million rows, with CPU time gated
        // as well as allocation, against baselines of their own.
        boolean timing = "timing".equalsIgnoreCase(System.getProperty("bench.tier", ""));
        int rows = intProperty("bench.rows", timing ? TIMING_ROWS : 100_000);
        return new BenchConfig(
                project.resolve("cases"),
                timing ? project.resolve("baselines").resolve("timing") : project.resolve("baselines"),
                project.resolve("build").resolve("data").resolve("rows" + rows),
                rows,
                intProperty("bench.warmup", 1),
                intProperty("bench.iterations", 3),
                doubleProperty("bench.tolerance", 0.10),
                (long) (doubleProperty("bench.floorMb", 8.0) * 1048576),
                listProperty("bench.only"),
                System.getProperty("bench.view", "matrix"),
                System.getProperty("bench.output", "text"),
                timing,
                doubleProperty("bench.cpuTolerance", 0.30),
                doubleProperty("bench.cpuFloorMs", 50.0));
    }

    /** The same layout at a smaller size, for the smoke test. */
    public BenchConfig withRows(int rows, int warmup, int iterations) {
        return new BenchConfig(casesDir, baselineDir,
                dataDir.getParent().resolve("rows" + rows), rows, warmup, iterations, tolerance,
                floorBytes, only, view, output, timingTier, cpuTolerance, cpuFloorMillis);
    }

    /**
     * Whether CPU time is compared with the baseline as well as allocation: in the timing tier,
     * where a query runs long enough that its time says something. At a hundred thousand rows a
     * query takes tens of milliseconds, mostly the JIT and the JVM, and its time is noise.
     */
    public boolean gateCpu() {
        return timingTier || Boolean.getBoolean("bench.gateCpu");
    }

    /**
     * True when each variant's result goes to a file rather than out as text: {@code
     * -Dbench.output=file} ends every query that does not already write with a WRITE to a file of
     * the format it reads, so what is timed includes writing that file.
     */
    public boolean fileOutput() {
        return "file".equalsIgnoreCase(output);
    }

    /** True when the results should be laid out as a format-by-model matrix. */
    public boolean matrixView() {
        return !"flat".equalsIgnoreCase(view);
    }

    /** The cases this run covers: everything, unless {@code -Dbench.only} named some. */
    public List<BenchCase> select(List<BenchCase> cases) {
        if (timingTier) {
            cases = cases.stream().filter(BenchCase::timing)
                    .map(c -> c.narrowedTo(within(c.shapes(), TIMING_SHAPES), within(c.formats(), TIMING_FORMATS)))
                    .toList();
        }
        if (only.isEmpty()) return cases;
        List<BenchCase> out = cases.stream().filter(c -> only.contains(c.id())).toList();
        if (out.isEmpty()) {
            throw new IllegalArgumentException("-Dbench.only matched no case: " + only
                    + "; corpus has " + cases.stream().map(BenchCase::id).toList());
        }
        return out;
    }

    /** Those of {@code names} that are in {@code allowed}; the first of them when none is. */
    private static List<String> within(List<String> names, List<String> allowed) {
        List<String> out = names.stream().filter(allowed::contains).toList();
        return out.isEmpty() ? List.of(names.get(0)) : out;
    }

    private static int intProperty(String key, int fallback) {
        String v = System.getProperty(key);
        return v == null || v.isBlank() ? fallback : Integer.parseInt(v.trim());
    }

    /** Comma-separated case ids, or empty for all of them. */
    private static List<String> listProperty(String key) {
        String v = System.getProperty(key);
        if (v == null || v.isBlank()) return List.of();
        return Arrays.stream(v.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
    }

    private static double doubleProperty(String key, double fallback) {
        String v = System.getProperty(key);
        return v == null || v.isBlank() ? fallback : Double.parseDouble(v.trim());
    }
}
