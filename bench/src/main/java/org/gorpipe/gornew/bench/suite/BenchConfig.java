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
                          long floorBytes, List<String> only, String view, String output) {

    public static BenchConfig fromProperties() {
        Path project = Paths.get("").toAbsolutePath();
        int rows = intProperty("bench.rows", 100_000);
        return new BenchConfig(
                project.resolve("cases"),
                project.resolve("baselines"),
                project.resolve("build").resolve("data").resolve("rows" + rows),
                rows,
                intProperty("bench.warmup", 1),
                intProperty("bench.iterations", 3),
                doubleProperty("bench.tolerance", 0.10),
                (long) (doubleProperty("bench.floorMb", 8.0) * 1048576),
                listProperty("bench.only"),
                System.getProperty("bench.view", "matrix"),
                System.getProperty("bench.output", "text"));
    }

    /** The same layout at a smaller size, for the smoke test. */
    public BenchConfig withRows(int rows, int warmup, int iterations) {
        return new BenchConfig(casesDir, baselineDir,
                dataDir.getParent().resolve("rows" + rows), rows, warmup, iterations, tolerance,
                floorBytes, only, view, output);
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
        if (only.isEmpty()) return cases;
        List<BenchCase> out = cases.stream().filter(c -> only.contains(c.id())).toList();
        if (out.isEmpty()) {
            throw new IllegalArgumentException("-Dbench.only matched no case: " + only
                    + "; corpus has " + cases.stream().map(BenchCase::id).toList());
        }
        return out;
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
