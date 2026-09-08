package org.gorpipe.gornew.bench.suite;

import org.gorpipe.gornew.bench.RowModelBenchmark;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Expands the corpus into variants and measures each one under every row model it names.
 *
 * The measuring itself is {@link RowModelBenchmark}, which also checks that the models agree on the
 * rows they produced — so a variant whose models disagree fails the run rather than quietly
 * reporting two numbers for two different answers.
 */
public final class BenchRunner {

    /** What one variant did, per model. */
    public record Measurement(String caseId,
                              String shape,
                              String format,
                              String query,
                              long rows,
                              Map<String, Long> heapBytesPerRun,
                              Map<String, Double> medianMillis,
                              Map<String, Double> spreadPercent,
                              Map<String, Long> arrowPeakBytes) {

        public String variant() {
            return BenchCase.variantId(shape, format);
        }
    }

    private final BenchConfig config;

    public BenchRunner(BenchConfig config) {
        this.config = config;
    }

    /** Generates whatever fixtures are missing, then runs every variant of every case. */
    public List<Measurement> run(List<BenchCase> cases) {
        DatasetGenerator generator = new DatasetGenerator(config.dataDir(), config.rows());
        generator.generate(shapesOf(cases), formatsOf(cases));

        List<Measurement> out = new ArrayList<>();
        for (BenchCase c : cases) {
            for (String shape : c.shapes()) {
                for (String format : c.formats()) {
                    out.add(measure(c, shape, format));
                }
            }
        }
        return out;
    }

    private Measurement measure(BenchCase c, String shape, String format) {
        // Absolute, because PGOR resolves its path itself rather than through the context's
        // project root, so a relative dataset name is looked up against the working directory.
        String query = c.queryFor(
                config.dataDir().resolve(DatasetGenerator.fileName(shape, format)).toString());
        RowModelBenchmark bench = new RowModelBenchmark(
                config.dataDir(), config.warmup(), config.iterations(), c.render(), c.parallelism());
        List<RowModelBenchmark.Result> results = bench.run(query, c.models());

        Map<String, Long> heap = new LinkedHashMap<>();
        Map<String, Double> median = new LinkedHashMap<>();
        Map<String, Double> spread = new LinkedHashMap<>();
        Map<String, Long> peak = new LinkedHashMap<>();
        long rows = 0;
        for (RowModelBenchmark.Result r : results) {
            heap.put(r.model(), r.heapBytesPerRun());
            median.put(r.model(), r.medianNanos() / 1e6);
            spread.put(r.model(), r.spreadPercent());
            peak.put(r.model(), r.arrowPeakBytes());
            rows = r.rows();
        }
        return new Measurement(c.id(), shape, format, query, rows, heap, median, spread, peak);
    }

    private static List<String> shapesOf(List<BenchCase> cases) {
        List<String> out = new ArrayList<>();
        for (BenchCase c : cases) {
            for (String s : c.shapes()) if (!out.contains(s)) out.add(s);
        }
        return out;
    }

    private static List<String> formatsOf(List<BenchCase> cases) {
        List<String> out = new ArrayList<>();
        for (BenchCase c : cases) {
            for (String f : c.formats()) if (!out.contains(f)) out.add(f);
        }
        return out;
    }

    /** Renders the measurements as a fixed-width table, one line per variant and model. */
    public static String format(List<Measurement> measurements) {
        StringBuilder sb = new StringBuilder();
        sb.append(String.format("%-22s %-12s %-7s %6s %10s %13s %9s %13s%n",
                "case", "shape", "format", "model", "rows", "heap MB/run", "median ms", "arrow peak MB"));
        for (Measurement m : measurements) {
            for (String model : m.heapBytesPerRun().keySet()) {
                long heap = m.heapBytesPerRun().get(model);
                long peak = m.arrowPeakBytes().getOrDefault(model, 0L);
                sb.append(String.format("%-22s %-12s %-7s %6s %10d %13s %9.1f %13s%n",
                        m.caseId(), m.shape(), m.format(), model, m.rows(),
                        heap < 0 ? "n/a" : String.format("%.1f", heap / 1048576.0),
                        m.medianMillis().get(model),
                        peak == 0 ? "-" : String.format("%.1f", peak / 1048576.0)));
            }
        }
        return sb.toString();
    }
}
