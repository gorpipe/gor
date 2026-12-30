package org.gorpipe.gornew.bench.suite;

import org.junit.BeforeClass;
import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Keeps the benchmark suite runnable, at a size that belongs in a unit test.
 *
 * The measurements themselves are not asserted — a number produced on a shared CI machine at two
 * thousand rows says nothing. What is asserted is that the corpus loads, that every case has a
 * committed baseline to compare against, that each dataset shape really has the property it claims,
 * and that every case still executes and produces the same rows under every model it names. The
 * last of those is the one that catches real breakage: {@link org.gorpipe.gornew.bench.RowModelBenchmark}
 * fails a variant whose models disagree.
 */
public class BenchSuiteTest {

    private static final int SMOKE_ROWS = 2000;

    private static BenchConfig config;
    private static List<BenchCase> cases;

    @BeforeClass
    public static void loadCorpus() {
        config = BenchConfig.fromProperties().withRows(SMOKE_ROWS, 0, 1);
        cases = CaseLoader.load(config.casesDir());
    }

    @Test
    public void corpusLoadsWithUniqueIds() {
        assertFalse(cases.isEmpty());
        Set<String> ids = new HashSet<>();
        for (BenchCase c : cases) {
            assertTrue("duplicate case id: " + c.id(), ids.add(c.id()));
            assertTrue("case " + c.id() + " does not use ${DS}", c.query().contains("${DS}"));
            assertFalse("case " + c.id() + " names no shape", c.shapes().isEmpty());
            assertFalse("case " + c.id() + " names no format", c.formats().isEmpty());
            for (String shape : c.shapes()) {
                assertTrue("case " + c.id() + " names unknown shape " + shape,
                        DatasetGenerator.SHAPES.contains(shape));
            }
            for (String format : c.formats()) {
                assertTrue("case " + c.id() + " names unknown format " + format,
                        DatasetGenerator.FORMATS.contains(format));
            }
        }
    }

    @Test
    public void everyCaseHasABaselineForEveryVariant() {
        for (BenchCase c : cases) {
            Map<String, Baselines.Entry> baseline = Baselines.read(config.baselineDir(), c.id());
            assertFalse("no baseline for case " + c.id()
                            + " — run ./gradlew :bench:accept and commit it",
                    baseline.isEmpty());
            for (String shape : c.shapes()) {
                for (String format : c.variantFormats()) {
                    String variant = BenchCase.variantId(shape, format);
                    Baselines.Entry entry = baseline.get(variant);
                    assertTrue("case " + c.id() + " has no baseline for " + variant,
                            entry != null);
                    for (String model : c.models()) {
                        // The old engine cannot read .arrow, so those variants carry the gornew
                        // models only.
                        if (model.equals(OldEngineBenchmark.MODEL) && format.equals("arrow")) {
                            continue;
                        }
                        assertTrue("case " + c.id() + "/" + variant + " has no baseline for model "
                                        + model,
                                entry.heapBytesPerRun().containsKey(model));
                    }
                }
            }
        }
    }

    @Test
    public void everyCaseRunsAndTheModelsAgree() {
        // Throws if two models produce different rows for the same query.
        List<BenchRunner.Measurement> measurements = new BenchRunner(config).run(cases);
        assertFalse(measurements.isEmpty());
        for (BenchRunner.Measurement m : measurements) {
            long expected = modelsOf(m.caseId()).stream()
                    .filter(model -> !(model.equals(OldEngineBenchmark.MODEL)
                            && m.format().equals("arrow")))
                    .count();
            assertEquals("no measurement for every model of " + m.caseId(),
                    expected, m.heapBytesPerRun().size());
            BenchCase c = cases.stream().filter(x -> x.id().equals(m.caseId())).findFirst().orElseThrow();
            for (var e : m.rows().entrySet()) {
                if (c.query().contains("${OUT}")) {
                    // A case that writes hands on no rows: what it made is the file.
                    java.nio.file.Path out = config.dataDir().resolve("out").resolve(
                            c.id() + "-" + m.shape() + "-" + e.getKey() + "."
                                    + c.nativeFormats().get(e.getKey()));
                    assertTrue("case " + m.caseId() + "/" + m.variant() + " wrote nothing under "
                            + e.getKey(), out.toFile().length() > 0);
                    continue;
                }
                assertTrue("case " + m.caseId() + "/" + m.variant() + " produced no rows under "
                        + e.getKey(), e.getValue() > 0);
            }
        }
    }

    /** Text differences between files of different formats are expected; within one, they are findings. */
    @Test
    public void textDifferencesAreFindingsOnlyBetweenModelsReadingTheSameFile() {
        Map<String, Long> rows = Map.of("heap", 5L, "line", 5L, "oldgor", 5L);
        Map<String, String> native_ = Map.of("heap", "arrow", "line", "gorz", "oldgor", "gorz");
        Map<String, String> oneFile = Map.of("heap", "gor", "line", "gor", "oldgor", "gor");

        BenchRunner.Measurement byFormat = measurement(rows, Map.of("heap", 1L, "line", 2L, "oldgor", 2L), native_);
        assertFalse(byFormat.textDisagrees());
        assertTrue(byFormat.textDiffersByFormat());

        BenchRunner.Measurement sameFormat = measurement(rows, Map.of("heap", 2L, "line", 1L, "oldgor", 2L), native_);
        assertTrue(sameFormat.textDisagrees());
        assertFalse(sameFormat.textDiffersByFormat());

        BenchRunner.Measurement oneFileDiffers = measurement(rows, Map.of("heap", 1L, "line", 1L, "oldgor", 2L), oneFile);
        assertTrue(oneFileDiffers.textDisagrees());

        BenchRunner.Measurement agree = measurement(rows, Map.of("heap", 1L, "line", 1L, "oldgor", 1L), native_);
        assertFalse(agree.textDisagrees());
        assertFalse(agree.textDiffersByFormat());
    }

    private static BenchRunner.Measurement measurement(Map<String, Long> rows, Map<String, Long> hashes,
                                                       Map<String, String> formats) {
        return new BenchRunner.Measurement("c", "uniform", "native", "q", rows, hashes, Map.of(), Map.of(),
                Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), formats);
    }

    /** The timing tier runs the cases marked for it, over uniform and wide text, with CPU time gated. */
    @Test
    public void theTimingTierRunsTheMarkedCasesOverUniformAndWideText() {
        BenchConfig timing = timingTier(config.baselineDir().resolve("timing"));
        List<BenchCase> selected = timing.select(cases);
        assertFalse(selected.isEmpty());
        assertEquals(cases.stream().filter(BenchCase::timing).count(), selected.size());
        for (BenchCase c : selected) {
            assertTrue(c.id(), BenchConfig.TIMING_SHAPES.containsAll(c.shapes()));
            assertTrue(c.id(), BenchConfig.TIMING_FORMATS.containsAll(c.formats()));
        }
        assertTrue(timing.gateCpu());
        assertFalse(config.gateCpu());
    }

    /** Every variant the timing tier runs has a baseline of its own, taken at a million rows. */
    @Test
    public void everyTimingVariantHasATimingBaseline() {
        BenchConfig timing = timingTier(config.baselineDir().resolve("timing"));
        for (BenchCase c : timing.select(cases)) {
            assertEquals("timing baselines of " + c.id() + " are not at a million rows",
                    BenchConfig.TIMING_ROWS, Baselines.baselineRows(timing.baselineDir(), c.id()));
            Map<String, Baselines.Entry> recorded = Baselines.read(timing.baselineDir(), c.id());
            for (String shape : c.shapes()) {
                for (String format : c.variantFormats()) {
                    assertTrue(c.id() + " has no timing baseline for " + shape + "." + format,
                            recorded.containsKey(BenchCase.variantId(shape, format)));
                }
            }
        }
    }

    /** CPU time counts as changed only past both its tolerance and its floor, and only when gated. */
    @Test
    public void cpuTimeRegressesOnlyPastBothItsToleranceAndItsFloor() throws IOException {
        Path dir = Files.createTempDirectory("bench-baselines");
        Baselines.write(dir, BenchConfig.TIMING_ROWS, List.of(timed(100.0)));
        BenchConfig timing = timingTier(dir);
        assertEquals("ok", cpuVerdict(timing, 140.0));         // 40% but only 40 ms
        assertEquals("REGRESSED", cpuVerdict(timing, 200.0));  // 100% and 100 ms
        assertEquals("IMPROVED", cpuVerdict(timing, 20.0));    // -80% and 80 ms
        assertTrue(BenchReport.hasRegression(BenchReport.compare(timing, List.of(timed(200.0)))));
        BenchConfig untimed = new BenchConfig(config.casesDir(), dir, config.dataDir(), BenchConfig.TIMING_ROWS,
                1, 3, 0.10, 8L << 20, List.of(), "matrix", "text", false, 0.30, 50.0);
        assertFalse(BenchReport.hasRegression(BenchReport.compare(untimed, List.of(timed(200.0)))));
    }

    private static String cpuVerdict(BenchConfig c, double cpu) {
        return BenchReport.compare(c, List.of(timed(cpu))).stream()
                .filter(l -> l.metric() == BenchReport.Metric.CPU).findFirst().orElseThrow().verdict();
    }

    private static BenchConfig timingTier(Path baselineDir) {
        return new BenchConfig(config.casesDir(), baselineDir, config.dataDir(), BenchConfig.TIMING_ROWS,
                1, 3, 0.10, 8L << 20, List.of(), "matrix", "text", true, 0.30, 50.0);
    }

    private static BenchRunner.Measurement timed(double cpuMillis) {
        return new BenchRunner.Measurement("c", "uniform", "gor", "q", Map.of("heap", 5L), Map.of("heap", 1L),
                Map.of("heap", 100L << 20), Map.of(), Map.of("heap", cpuMillis), Map.of(), Map.of("heap", cpuMillis),
                Map.of(), Map.of(), Map.of(), Map.of());
    }

    @Test
    public void datasetShapesHaveThePropertiesTheyClaim() throws IOException {
        new DatasetGenerator(config.dataDir(), SMOKE_ROWS)
                .generate(DatasetGenerator.SHAPES, List.of("gor"));

        // buckets: a row a bucket, a character a tag in its values, the tag files beside it.
        assertEquals("Chrom\tPos\tRef\tAlt\tbucket\tvalues", headerOf("buckets"));
        assertTrue(rowsOf("buckets").stream().allMatch(line -> line.split("\t")[5].length() == 100));
        assertTrue(Files.exists(config.dataDir().resolve(DatasetGenerator.TAG_BUCKETS)));
        assertTrue(Files.exists(config.dataDir().resolve(DatasetGenerator.TAGS)));

        // wide: the extra columns are what make projection pruning worth measuring.
        assertEquals(40, headerOf("wide").split("\t").length);
        assertEquals(7, headerOf("uniform").split("\t").length);

        // nullheavy: empty fields, which dense data never produces.
        assertTrue("nullheavy has no empty cells", rowsOf("nullheavy").stream()
                .anyMatch(line -> line.contains("\t\t") || line.endsWith("\t")));
        assertFalse("uniform should be dense", rowsOf("uniform").stream()
                .anyMatch(line -> line.contains("\t\t") || line.endsWith("\t")));

        // unicode: text the byte-for-byte string paths cannot take.
        assertTrue("unicode has no non-ASCII text", rowsOf("unicode").stream()
                .anyMatch(line -> line.chars().anyMatch(ch -> ch > 0x7f)));

        // longstrings: the cost is in the bytes, not the row count.
        assertTrue("longstrings has no long values", rowsOf("longstrings").stream()
                .anyMatch(line -> line.length() > 200));

        // skewed: one key takes the great majority of the rows.
        List<String> skewed = rowsOf("skewed");
        long onGene1 = skewed.stream().filter(line -> line.split("\t")[4].equals("GENE1")).count();
        assertTrue("expected a dominant group key, got " + onGene1 + " of " + skewed.size(),
                onGene1 > skewed.size() * 0.8);

        // awkward: CRLF, no ##types line, cells that are no number, and bytes that are not UTF-8.
        byte[] awkward = Files.readAllBytes(config.dataDir().resolve(DatasetGenerator.fileName("awkward", "gor")));
        String text = new String(awkward, StandardCharsets.ISO_8859_1);
        assertTrue(text.startsWith("#Chrom\tPos\t"));
        assertTrue(text.contains("\r\n") && !text.replace("\r\n", "").contains("\n"));
        assertTrue(text.contains("\tNA\t") && text.contains("\t3,4\t") && text.contains("\tNaN\r\n"));
        assertTrue("awkward has no byte that is not UTF-8", text.indexOf('\u00FF') >= 0);
    }

    @Test
    public void generationIsReproducible() throws IOException {
        Path dir = config.dataDir();
        new DatasetGenerator(dir, SMOKE_ROWS).generate(List.of("uniform"), List.of("gor"));
        byte[] first = Files.readAllBytes(dir.resolve("uniform.gor"));

        Files.delete(dir.resolve("uniform.gor"));
        new DatasetGenerator(dir, SMOKE_ROWS).generate(List.of("uniform"), List.of("gor"));

        // A measurement is only repeatable if the data is: the seed is fixed per shape.
        assertTrue("regenerating the same shape produced different bytes",
                java.util.Arrays.equals(first, Files.readAllBytes(dir.resolve("uniform.gor"))));
    }

    // --- helpers ---

    private List<String> modelsOf(String caseId) {
        return cases.stream().filter(c -> c.id().equals(caseId)).findFirst().orElseThrow().models();
    }

    /** The header line, which follows the types pragma. */
    private static String headerOf(String shape) throws IOException {
        return lines(shape).get(1).substring(1);
    }

    /** The data lines, past the types pragma and the header. */
    private static List<String> rowsOf(String shape) throws IOException {
        List<String> all = lines(shape);
        return all.subList(2, all.size());
    }

    private static List<String> lines(String shape) throws IOException {
        return Files.readAllLines(
                config.dataDir().resolve(DatasetGenerator.fileName(shape, "gor")),
                StandardCharsets.UTF_8);
    }
}
