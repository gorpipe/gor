package org.gorpipe.gornew.bench.suite;

import org.gorpipe.gornew.bench.RowModelBenchmark;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Expands the corpus into variants and measures each one under every model it names.
 *
 * gornew's own row models go through {@link RowModelBenchmark}, which also checks that they agree
 * on the rows they produced — so a variant whose models disagree fails the run rather than quietly
 * reporting two numbers for two different answers. The old engine goes through
 * {@link OldEngineBenchmark}; its row count is compared too, but a disagreement there is reported
 * rather than thrown, because a difference between the two engines is a compatibility finding and
 * not a broken benchmark.
 */
public final class BenchRunner {

    /**
     * What one variant did, per model: rows produced, memory allocated, and time — wall clock and
     * CPU. Memory is the minimum across iterations, wall time the median with its spread, CPU time
     * the median. Wall time alone hides whether a parallel query is using its threads; CPU beside
     * it does not.
     */
    public record Measurement(String caseId,
                              String shape,
                              String format,
                              String query,
                              Map<String, Long> rows,
                              Map<String, Long> outputHash,
                              Map<String, Long> heapBytesPerRun,
                              Map<String, Double> heapSpreadPercent,
                              Map<String, Double> medianMillis,
                              Map<String, Double> minMillis,
                              Map<String, Double> cpuMillis,
                              Map<String, Double> spreadPercent,
                              Map<String, Long> arrowPeakBytes,
                              Map<String, Long> offHeapBytesPerRun,
                              Map<String, String> readFormats) {

        public String variant() {
            return BenchCase.variantId(shape, format);
        }

        /** True when the models did not all produce the same number of rows. */
        public boolean rowsDisagree() {
            return new LinkedHashSet<>(rows.values()).size() > 1;
        }

        /**
         * True when the models agree on the row count but two that read the same file did not
         * write the same text: a compatibility finding.
         */
        public boolean textDisagrees() {
            if (rowsDisagree()) return false;
            Map<String, Long> byFormat = new java.util.HashMap<>();
            for (Map.Entry<String, Long> e : outputHash.entrySet()) {
                Long seen = byFormat.putIfAbsent(readFormats.get(e.getKey()), e.getValue());
                if (seen != null && !seen.equals(e.getValue())) return true;
            }
            return false;
        }

        /**
         * True when models reading different native files wrote different text, and those reading
         * the same one agree. Expected where one format holds values rather than their text: an
         * Arrow file's double is written back without the source's trailing zeros.
         */
        public boolean textDiffersByFormat() {
            return !rowsDisagree() && !textDisagrees() && new LinkedHashSet<>(outputHash.values()).size() > 1;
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
                if (c.isNative()) {
                    out.add(measureNative(c, shape));
                    continue;
                }
                for (String format : c.formats()) {
                    out.add(measure(c, shape, format));
                }
            }
        }
        return out;
    }

    /**
     * One shape of a native case: each model reads the data in its own format, measured on its
     * own. Their cells are not compared — an Arrow file types its columns and a GORZ does not —
     * but their row counts are, as for every variant.
     */
    private Measurement measureNative(BenchCase c, String shape) {
        Map<String, Long> rows = new LinkedHashMap<>();
        Map<String, Long> hashes = new LinkedHashMap<>();
        Map<String, Long> heap = new LinkedHashMap<>();
        Map<String, Double> heapSpread = new LinkedHashMap<>();
        Map<String, Double> median = new LinkedHashMap<>();
        Map<String, Double> minMillis = new LinkedHashMap<>();
        Map<String, Double> cpu = new LinkedHashMap<>();
        Map<String, Double> spread = new LinkedHashMap<>();
        Map<String, Long> peak = new LinkedHashMap<>();
        Map<String, Long> offHeap = new LinkedHashMap<>();
        String first = null;
        Map<String, java.nio.file.Path> written = new LinkedHashMap<>();
        for (String model : c.models()) {
            String format = c.nativeFormats().get(model);
            if (format == null) {
                throw new IllegalStateException("Native case " + c.id() + " names no format for " + model);
            }
            // ${OUT}, where the query writes, is a file of the model's own format too: a round
            // trip from a native file through GOR and back to one.
            String out = outputFile(c, shape, model, format);
            List<String> queries = c.queriesFor(
                            config.dataDir().resolve(DatasetGenerator.fileName(shape, format)).toString())
                    .stream().map(q -> q.replace("${OUT}", out)).toList();
            if (writes(queries)) written.put(model, java.nio.file.Paths.get(out));
            if (first == null) first = queries.get(0);
            if (model.equals(OldEngineBenchmark.MODEL)) {
                OldEngineBenchmark.Result r = new OldEngineBenchmark(
                        config.dataDir(), config.warmup(), config.iterations(), textDir()).run(queries);
                rows.put(model, r.rows());
                hashes.put(model, r.outputHash());
                heap.put(model, r.heapBytesPerRun());
                heapSpread.put(model, r.heapSpreadPercent());
                median.put(model, r.medianNanos() / 1e6);
                minMillis.put(model, r.minNanos() / 1e6);
                cpu.put(model, r.cpuNanosPerRun() / 1e6);
                spread.put(model, r.spreadPercent());
                peak.put(model, 0L);
                offHeap.put(model, 0L);
                continue;
            }
            RowModelBenchmark bench = new RowModelBenchmark(
                    config.dataDir(), config.warmup(), config.iterations(), c.parallelism(), textDir());
            for (RowModelBenchmark.Result r : bench.run(queries, List.of(model))) {
                rows.put(r.model(), r.rows());
                hashes.put(r.model(), r.outputHash());
                heap.put(r.model(), r.heapBytesPerRun());
                heapSpread.put(r.model(), r.heapSpreadPercent());
                median.put(r.model(), r.medianNanos() / 1e6);
                minMillis.put(r.model(), r.minNanos() / 1e6);
                cpu.put(r.model(), r.cpuNanosPerRun() / 1e6);
                spread.put(r.model(), r.spreadPercent());
                peak.put(r.model(), r.arrowPeakBytes());
                offHeap.put(r.model(), r.offHeapBytesPerRun());
            }
        }
        // A case that writes is checked on what it wrote, read back the same way for every model.
        for (Map.Entry<String, java.nio.file.Path> e : written.entrySet()) {
            RowModelBenchmark.Result back = readBack(List.of(e.getValue()));
            rows.put(e.getKey(), back.rows());
            hashes.put(e.getKey(), back.outputHash());
        }
        return new Measurement(c.id(), shape, BenchCase.NATIVE, first, rows, hashes, heap, heapSpread,
                median, minMillis, cpu, spread, peak, offHeap, c.nativeFormats());
    }

    private Measurement measure(BenchCase c, String shape, String format) {
        // Absolute, because PGOR resolves its path itself rather than through the context's
        // project root, so a relative dataset name is looked up against the working directory.
        List<String> queries = c.queriesFor(
                config.dataDir().resolve(DatasetGenerator.fileName(shape, format)).toString());
        String query = queries.get(0);

        Map<String, Long> rows = new LinkedHashMap<>();
        Map<String, Long> hashes = new LinkedHashMap<>();
        Map<String, Long> heap = new LinkedHashMap<>();
        Map<String, Double> heapSpread = new LinkedHashMap<>();
        Map<String, Double> median = new LinkedHashMap<>();
        Map<String, Double> minMillis = new LinkedHashMap<>();
        Map<String, Double> cpu = new LinkedHashMap<>();
        Map<String, Double> spread = new LinkedHashMap<>();
        Map<String, Long> peak = new LinkedHashMap<>();
        Map<String, Long> offHeap = new LinkedHashMap<>();

        List<String> gornewModels = new ArrayList<>(c.models());
        boolean wantsOld = gornewModels.remove(OldEngineBenchmark.MODEL);
        // Writing to a file: each model writes its own, so each runs its own queries.
        boolean toFile = config.fileOutput() && !writes(queries);
        Map<String, List<java.nio.file.Path>> written = new LinkedHashMap<>();

        if (!gornewModels.isEmpty()) {
            RowModelBenchmark bench = new RowModelBenchmark(
                    config.dataDir(), config.warmup(), config.iterations(),
                    c.parallelism(), textDir());
            List<RowModelBenchmark.Result> results = new ArrayList<>();
            if (toFile) {
                for (String model : gornewModels) {
                    List<java.nio.file.Path> files = fileOutputs(c, shape, model, format, queries.size());
                    written.put(model, files);
                    results.addAll(bench.run(writingTo(queries, files), List.of(model)));
                }
            } else {
                results.addAll(bench.run(queries, gornewModels));
            }
            for (RowModelBenchmark.Result r : results) {
                rows.put(r.model(), r.rows());
                hashes.put(r.model(), r.outputHash());
                heap.put(r.model(), r.heapBytesPerRun());
                heapSpread.put(r.model(), r.heapSpreadPercent());
                median.put(r.model(), r.medianNanos() / 1e6);
                minMillis.put(r.model(), r.minNanos() / 1e6);
                cpu.put(r.model(), r.cpuNanosPerRun() / 1e6);
                spread.put(r.model(), r.spreadPercent());
                peak.put(r.model(), r.arrowPeakBytes());
                offHeap.put(r.model(), r.offHeapBytesPerRun());
            }
        }

        if (wantsOld && supportsOldEngine(format)) {
            OldEngineBenchmark old = new OldEngineBenchmark(
                    config.dataDir(), config.warmup(), config.iterations(), textDir());
            List<String> oldQueries = queries;
            if (toFile) {
                List<java.nio.file.Path> files = fileOutputs(c, shape, OldEngineBenchmark.MODEL, format, queries.size());
                written.put(OldEngineBenchmark.MODEL, files);
                oldQueries = writingTo(queries, files);
            }
            OldEngineBenchmark.Result r = old.run(oldQueries);
            rows.put(OldEngineBenchmark.MODEL, r.rows());
            hashes.put(OldEngineBenchmark.MODEL, r.outputHash());
            heap.put(OldEngineBenchmark.MODEL, r.heapBytesPerRun());
            heapSpread.put(OldEngineBenchmark.MODEL, r.heapSpreadPercent());
            median.put(OldEngineBenchmark.MODEL, r.medianNanos() / 1e6);
            minMillis.put(OldEngineBenchmark.MODEL, r.minNanos() / 1e6);
            cpu.put(OldEngineBenchmark.MODEL, r.cpuNanosPerRun() / 1e6);
            spread.put(OldEngineBenchmark.MODEL, r.spreadPercent());
            peak.put(OldEngineBenchmark.MODEL, 0L);
            offHeap.put(OldEngineBenchmark.MODEL, 0L);
        }

        // The check, once the measuring is over: each model's files, read back the same way, so
        // the rows and their text are compared rather than the bytes each engine laid them out in.
        for (Map.Entry<String, List<java.nio.file.Path>> e : written.entrySet()) {
            RowModelBenchmark.Result back = readBack(e.getValue());
            rows.put(e.getKey(), back.rows());
            hashes.put(e.getKey(), back.outputHash());
        }

        Map<String, String> formats = new LinkedHashMap<>();
        for (String model : rows.keySet()) formats.put(model, format);
        return new Measurement(c.id(), shape, toFile ? format + ">file" : format, query, rows, hashes, heap, heapSpread,
                median, minMillis, cpu, spread, peak, offHeap, formats);
    }

    /** Whether any of the queries already ends by writing a file. */
    private static boolean writes(List<String> queries) {
        return queries.stream().anyMatch(gorsat.Utilities.MacroUtilities::isLastCommandWrite);
    }

    /**
     * The queries, each ending by writing its result to its own file.
     *
     * A PGOR query's WRITE would run once per chromosome, each partition writing the same file —
     * in old gorpipe as in gornew — so only one chromosome would be left in it. A PGOR result is
     * gathered first, as an old gorpipe script would: {@code create #r# = pgor ...; gor [#r#] | write}.
     */
    private static List<String> writingTo(List<String> queries, List<java.nio.file.Path> files) {
        List<String> out = new ArrayList<>(queries.size());
        for (int i = 0; i < queries.size(); i++) {
            String q = queries.get(i).trim();
            String write = " | write " + files.get(i);
            out.add(q.toLowerCase().startsWith("pgor ")
                    ? "create #result# = " + q + "; gor [#result#]" + write
                    : q + write);
        }
        return out;
    }

    /** Where a model writes a variant's results in file mode: one file a query, of the format read. */
    private List<java.nio.file.Path> fileOutputs(BenchCase c, String shape, String model, String format, int n) {
        java.nio.file.Path dir = config.dataDir().resolve("out").resolve("file");
        try {
            java.nio.file.Files.createDirectories(dir);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException("Failed to create " + dir, e);
        }
        List<java.nio.file.Path> files = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            String suffix = n == 1 ? "" : "-" + i;
            files.add(dir.resolve(c.id() + "-" + shape + "-" + model + suffix + "." + format).toAbsolutePath());
        }
        return files;
    }

    /** Files read back as text under one model, so every engine's files are compared alike. */
    private RowModelBenchmark.Result readBack(List<java.nio.file.Path> files) {
        List<String> reads = files.stream().map(f -> "gor " + f).toList();
        java.nio.file.Path dir = config.dataDir().resolve("out").resolve("readback");
        return new RowModelBenchmark(config.dataDir(), 0, 1, 1, dir).run(reads, List.of("heap")).get(0);
    }

    /**
     * Where each model writes the text output of a run, one file a model: every variant writes
     * there in turn, so only the last variant's files are left to look at.
     */
    private java.nio.file.Path textDir() {
        return config.dataDir().resolve("out").resolve("text");
    }

    /** Where a native case's model writes its output, created if need be; overwritten each run. */
    private String outputFile(BenchCase c, String shape, String model, String format) {
        java.nio.file.Path dir = config.dataDir().resolve("out");
        try {
            java.nio.file.Files.createDirectories(dir);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException("Failed to create " + dir, e);
        }
        return dir.resolve(c.id() + "-" + shape + "-" + model + "." + format).toString();
    }

    /**
     * The old engine has no Arrow reader, so an .arrow variant is measured under the gornew models
     * only. That asymmetry is the point of having the format: it is a gornew-native path.
     */
    private static boolean supportsOldEngine(String format) {
        return !format.equals("arrow");
    }

    private static List<String> shapesOf(List<BenchCase> cases) {
        Set<String> out = new LinkedHashSet<>();
        for (BenchCase c : cases) out.addAll(c.shapes());
        return new ArrayList<>(out);
    }

    private static List<String> formatsOf(List<BenchCase> cases) {
        Set<String> out = new LinkedHashSet<>();
        for (BenchCase c : cases) {
            if (c.isNative()) out.addAll(c.nativeFormats().values());
            else out.addAll(c.formats());
        }
        return new ArrayList<>(out);
    }

    /** Renders the measurements as a fixed-width table, one line per variant and model. */
    public static String format(List<Measurement> measurements) {
        StringBuilder sb = new StringBuilder();
        sb.append(String.format("%-22s %-12s %-7s %7s %9s %11s %8s %9s %8s %8s %9s %12s%n",
                "case", "shape", "format", "model", "rows",
                "heap MB", "heap+/-", "wall ms", "min ms", "cpu ms", "arrow MB", "off-heap MB"));
        List<Measurement> disagreements = new ArrayList<>();
        for (Measurement m : measurements) {
            if (m.rowsDisagree()) disagreements.add(m);
            for (String model : m.heapBytesPerRun().keySet()) {
                long heap = m.heapBytesPerRun().get(model);
                long peak = m.arrowPeakBytes().getOrDefault(model, 0L);
                long offHeap = m.offHeapBytesPerRun().getOrDefault(model, 0L);
                sb.append(String.format("%-22s %-12s %-7s %7s %9d %11s %7.0f%% %9.1f %8.1f %8.1f %9s %12s%n",
                        m.caseId(), m.shape(), m.format(), model, m.rows().get(model),
                        heap < 0 ? "n/a" : String.format("%.1f", heap / 1048576.0),
                        m.heapSpreadPercent().getOrDefault(model, 0.0),
                        m.medianMillis().get(model),
                        m.minMillis().get(model),
                        m.cpuMillis().get(model),
                        peak == 0 ? "-" : String.format("%.1f", peak / 1048576.0),
                        offHeap == 0 ? "-" : String.format("%.1f", offHeap / 1048576.0)));
            }
        }
        sb.append(disagreementNote(disagreements));
        sb.append(textNote(measurements));
        return sb.toString();
    }

    /**
     * Renders the measurements as one matrix per case and shape: input formats down the side,
     * models across the top, and a block of columns per figure.
     *
     * This is the layout the comparison actually wants — the question is always what a given data
     * shape costs in format A under model B — and it makes the gaps in the matrix visible rather
     * than leaving them as absent rows: the old engine has no Arrow reader, so those cells read
     * n/a instead of silently not existing.
     */
    public static String formatMatrix(List<Measurement> measurements) {
        StringBuilder sb = new StringBuilder();
        List<String> models = modelOrder(measurements);
        List<Measurement> disagreements = new ArrayList<>();

        String currentGroup = null;
        for (Measurement m : measurements) {
            if (m.rowsDisagree()) disagreements.add(m);
        }
        for (String group : groupOrder(measurements)) {
            List<Measurement> rows = measurements.stream()
                    .filter(m -> groupOf(m).equals(group)).toList();
            if (!group.equals(currentGroup)) {
                sb.append('\n').append(group).append('\n');
                currentGroup = group;
            }
            sb.append(header(models));
            for (Measurement m : rows) {
                sb.append(String.format("%-8s %9s", m.format(), rowsOf(m)));
                appendCells(sb, models, m, model -> {
                    Long heap = m.heapBytesPerRun().get(model);
                    return heap == null ? null : String.format("%.1f", heap / 1048576.0);
                });
                appendCells(sb, models, m, model -> {
                    Long off = m.offHeapBytesPerRun().get(model);
                    return off == null ? null : off == 0 ? "-" : String.format("%.1f", off / 1048576.0);
                });
                appendCells(sb, models, m, model -> {
                    Double wall = m.medianMillis().get(model);
                    return wall == null ? null : String.format("%.1f", wall);
                });
                appendCells(sb, models, m, model -> {
                    Double cpu = m.cpuMillis().get(model);
                    return cpu == null ? null : String.format("%.1f", cpu);
                });
                sb.append('\n');
            }
        }
        sb.append(disagreementNote(disagreements));
        sb.append(textNote(measurements));
        return sb.toString();
    }

    private static String header(List<String> models) {
        StringBuilder sb = new StringBuilder();
        sb.append(String.format("%-8s %9s", "format", "rows"));
        for (String block : List.of("heap MB", "off-heap MB", "wall ms", "cpu ms")) {
            sb.append("  |");
            for (String model : models) {
                sb.append(String.format(" %8s", abbreviate(model, block)));
            }
        }
        sb.append('\n');
        return sb.toString();
    }

    /** Column labels carry both the figure and the model, since the blocks repeat the models. */
    private static String abbreviate(String model, String block) {
        String figure = switch (block) {
            case "heap MB" -> "MB";
            case "off-heap MB" -> "off";
            case "wall ms" -> "ms";
            default -> "cpu";
        };
        return model + ":" + figure;
    }

    private static void appendCells(StringBuilder sb, List<String> models, Measurement m,
                                    java.util.function.Function<String, String> cell) {
        sb.append("  |");
        for (String model : models) {
            String value = cell.apply(model);
            sb.append(String.format(" %8s", value == null ? "n/a" : value));
        }
    }

    /** Row counts agree in all but the pathological case, so one number will do when they do. */
    private static String rowsOf(Measurement m) {
        if (m.rows().isEmpty()) return "-";
        if (m.rowsDisagree()) return "differ";
        return String.valueOf(m.rows().values().iterator().next());
    }

    private static List<String> modelOrder(List<Measurement> measurements) {
        Set<String> out = new LinkedHashSet<>();
        for (Measurement m : measurements) out.addAll(m.heapBytesPerRun().keySet());
        return new ArrayList<>(out);
    }

    private static List<String> groupOrder(List<Measurement> measurements) {
        Set<String> out = new LinkedHashSet<>();
        for (Measurement m : measurements) out.add(groupOf(m));
        return new ArrayList<>(out);
    }

    private static String groupOf(Measurement m) {
        return m.caseId() + "  /  " + m.shape();
    }

    private static String disagreementNote(List<Measurement> disagreements) {
        if (disagreements.isEmpty()) return "";
        StringBuilder sb = new StringBuilder("\n");
        sb.append("Engines disagreed on row counts — a compatibility finding, not a"
                + " measurement error:\n");
        for (Measurement m : disagreements) {
            sb.append("  ").append(m.caseId()).append(' ').append(m.variant())
                    .append("  ").append(m.rows()).append('\n');
        }
        return sb.toString();
    }

    /**
     * The variants whose models agreed on the rows but wrote different text. gornew's own models
     * cannot get here — a run fails when they differ — so this is gornew against old gorpipe:
     * what to look at for a compatibility gap. Models reading different native files are listed
     * apart, since a format that holds values rather than text is expected to write them back
     * differently.
     */
    private static String textNote(List<Measurement> measurements) {
        List<Measurement> differ = measurements.stream().filter(Measurement::textDisagrees).toList();
        List<Measurement> byFormat = measurements.stream().filter(Measurement::textDiffersByFormat).toList();
        StringBuilder sb = new StringBuilder();
        if (!differ.isEmpty()) {
            sb.append("\nEngines agreed on the rows but wrote different text:\n");
            for (Measurement m : differ) appendHashGroups(sb, m);
        }
        if (!byFormat.isEmpty()) {
            sb.append("\nModels reading different native files wrote different text — expected, a typed\n")
              .append("format keeps values, not their text (an Arrow double loses trailing zeros):\n");
            for (Measurement m : byFormat) appendHashGroups(sb, m);
        }
        return sb.toString();
    }

    private static void appendHashGroups(StringBuilder sb, Measurement m) {
        Map<Long, List<String>> byHash = new LinkedHashMap<>();
        m.outputHash().forEach((model, h) -> byHash.computeIfAbsent(h, k -> new ArrayList<>()).add(model));
        sb.append("  ").append(m.caseId()).append(' ').append(m.variant()).append("  ")
                .append(byHash.values()).append('\n');
    }

    /** True when any variant's models produced different row counts. */
    public static boolean hasRowDisagreement(List<Measurement> measurements) {
        return measurements.stream().anyMatch(Measurement::rowsDisagree);
    }
}
