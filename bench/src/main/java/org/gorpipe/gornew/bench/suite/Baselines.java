package org.gorpipe.gornew.bench.suite;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The committed measurements, one file per case.
 *
 * Allocation is what is baselined. It is deterministic to within a rounding error — repeated runs
 * of the same query under the same model land within a fraction of a megabyte — so a change in it
 * is a real change in what the engine does, and worth failing a review over. Time is recorded
 * alongside, and compared only in the timing tier: at the default size its spread across
 * iterations is routinely wider than the differences being measured.
 */
public final class Baselines {

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);

    private Baselines() {}

    /** One baselined variant: how many rows each model produced, and what each allocated. */
    public record Entry(Map<String, Long> rows, Map<String, Long> heapBytesPerRun, Map<String, Double> cpuMillis) {}

    public static Path fileFor(Path baselineDir, String caseId) {
        return baselineDir.resolve(caseId + ".json");
    }

    /** Rewrites the baseline files for the cases these measurements cover. */
    public static void write(Path baselineDir, int rows, List<BenchRunner.Measurement> measurements) {
        Map<String, List<BenchRunner.Measurement>> byCase = new LinkedHashMap<>();
        for (BenchRunner.Measurement m : measurements) {
            byCase.computeIfAbsent(m.caseId(), k -> new ArrayList<>()).add(m);
        }
        try {
            Files.createDirectories(baselineDir);
            for (var e : byCase.entrySet()) {
                ObjectNode root = MAPPER.createObjectNode();
                root.put("case", e.getKey());
                root.put("rows", rows);
                ObjectNode variants = root.putObject("variants");
                // Sorted, so a re-record produces a reviewable diff rather than a reordering.
                for (BenchRunner.Measurement m : sorted(e.getValue())) {
                    ObjectNode v = variants.putObject(m.variant());
                    // Per model, because the old engine is one of them and a row count that
                    // differs from gornew's is a finding worth having on the record.
                    ObjectNode rowsNode = v.putObject("rows");
                    for (var rw : new TreeMap<>(m.rows()).entrySet()) {
                        rowsNode.put(rw.getKey(), rw.getValue());
                    }
                    ObjectNode heap = v.putObject("heapBytesPerRun");
                    for (var h : new TreeMap<>(m.heapBytesPerRun()).entrySet()) {
                        heap.put(h.getKey(), h.getValue());
                    }
                    // Time is recorded for context. It is compared only in the timing tier, where a
                    // query runs long enough for it to mean something (BenchConfig.gateCpu).
                    ObjectNode millis = v.putObject("wallMillisAdvisory");
                    for (var t : new TreeMap<>(m.medianMillis()).entrySet()) {
                        millis.put(t.getKey(), Math.round(t.getValue() * 10) / 10.0);
                    }
                    ObjectNode cpu = v.putObject("cpuMillisAdvisory");
                    for (var t : new TreeMap<>(m.cpuMillis()).entrySet()) {
                        cpu.put(t.getKey(), Math.round(t.getValue() * 10) / 10.0);
                    }
                }
                MAPPER.writeValue(fileFor(baselineDir, e.getKey()).toFile(), root);
            }
        } catch (IOException io) {
            throw new UncheckedIOException("Failed to write baselines to " + baselineDir, io);
        }
    }

    private static List<BenchRunner.Measurement> sorted(List<BenchRunner.Measurement> in) {
        List<BenchRunner.Measurement> out = new ArrayList<>(in);
        out.sort((a, b) -> a.variant().compareTo(b.variant()));
        return out;
    }

    /** The baselined entries for one case, keyed by variant; empty when the case has no file yet. */
    public static Map<String, Entry> read(Path baselineDir, String caseId) {
        Path file = fileFor(baselineDir, caseId);
        if (!Files.exists(file)) return Map.of();
        try {
            JsonNode root = MAPPER.readTree(file.toFile());
            Map<String, Entry> out = new LinkedHashMap<>();
            JsonNode variants = root.path("variants");
            variants.fieldNames().forEachRemaining(variant -> {
                JsonNode v = variants.get(variant);
                Map<String, Long> heap = new LinkedHashMap<>();
                JsonNode h = v.path("heapBytesPerRun");
                h.fieldNames().forEachRemaining(model -> heap.put(model, h.get(model).asLong()));
                Map<String, Long> rows = new LinkedHashMap<>();
                JsonNode rw = v.path("rows");
                rw.fieldNames().forEachRemaining(model -> rows.put(model, rw.get(model).asLong()));
                Map<String, Double> cpu = new LinkedHashMap<>();
                JsonNode c = v.path("cpuMillisAdvisory");
                c.fieldNames().forEachRemaining(model -> cpu.put(model, c.get(model).asDouble()));
                out.put(variant, new Entry(rows, heap, cpu));
            });
            return out;
        } catch (IOException io) {
            throw new UncheckedIOException("Failed to read " + file, io);
        }
    }

    /** The row count the committed baselines were taken at, or -1 when there are none. */
    public static long baselineRows(Path baselineDir, String caseId) {
        Path file = fileFor(baselineDir, caseId);
        if (!Files.exists(file)) return -1;
        try {
            return MAPPER.readTree(file.toFile()).path("rows").asLong(-1);
        } catch (IOException io) {
            throw new UncheckedIOException("Failed to read " + file, io);
        }
    }

    @SuppressWarnings("unused")
    private static ArrayNode unused() {
        return MAPPER.createArrayNode();
    }
}
