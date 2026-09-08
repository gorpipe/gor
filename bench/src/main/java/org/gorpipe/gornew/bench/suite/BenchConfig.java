package org.gorpipe.gornew.bench.suite;

import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Where the suite reads and writes, and how hard it runs.
 *
 * Everything is overridable with a {@code -Dbench.*} property so a run can be made cheap without
 * editing the corpus: {@code ./gradlew :bench:run -Dbench.rows=20000 -Dbench.iterations=3}. The
 * data directory is named after the row count, so runs at different sizes do not overwrite each
 * other's fixtures.
 */
public record BenchConfig(Path casesDir, Path baselineDir, Path dataDir,
                          int rows, int warmup, int iterations, double tolerance) {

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
                doubleProperty("bench.tolerance", 0.10));
    }

    /** The same layout at a smaller size, for the smoke test. */
    public BenchConfig withRows(int rows, int warmup, int iterations) {
        return new BenchConfig(casesDir, baselineDir,
                dataDir.getParent().resolve("rows" + rows), rows, warmup, iterations, tolerance);
    }

    private static int intProperty(String key, int fallback) {
        String v = System.getProperty(key);
        return v == null || v.isBlank() ? fallback : Integer.parseInt(v.trim());
    }

    private static double doubleProperty(String key, double fallback) {
        String v = System.getProperty(key);
        return v == null || v.isBlank() ? fallback : Double.parseDouble(v.trim());
    }
}
