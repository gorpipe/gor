package org.gorpipe.gornew.bench.suite;

import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/** Reads the case corpus from {@code cases/}. */
public final class CaseLoader {

    private static final List<String> DEFAULT_MODELS = List.of("heap", "arrow");
    private static final List<String> DEFAULT_FORMATS = List.of("gor");
    private static final List<String> DEFAULT_SHAPES = List.of("uniform");

    private CaseLoader() {}

    /** Every case in every file under {@code dir}, in file then document order. */
    public static List<BenchCase> load(Path dir) {
        List<BenchCase> cases = new ArrayList<>();
        try (Stream<Path> files = Files.list(dir)) {
            for (Path f : files.filter(p -> p.getFileName().toString().endsWith(".yml")).sorted().toList()) {
                cases.addAll(loadFile(f));
            }
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read cases from " + dir, e);
        }
        if (cases.isEmpty()) {
            throw new IllegalStateException("No cases found in " + dir);
        }
        return cases;
    }

    @SuppressWarnings("unchecked")
    private static List<BenchCase> loadFile(Path file) {
        try (Reader r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            Object doc = new Yaml().load(r);
            if (doc == null) return List.of();
            List<Map<String, Object>> entries = (List<Map<String, Object>>) doc;
            List<BenchCase> out = new ArrayList<>(entries.size());
            for (Map<String, Object> e : entries) {
                out.add(new BenchCase(
                        require(e, "id", file),
                        String.valueOf(e.getOrDefault("behavior", "")),
                        require(e, "query", file),
                        strings(e.get("shapes"), DEFAULT_SHAPES),
                        strings(e.get("formats"), DEFAULT_FORMATS),
                        strings(e.get("models"), DEFAULT_MODELS),
                        strings(e.get("seeks"), List.of()),
                        Boolean.TRUE.equals(e.get("render")),
                        e.get("parallelism") == null ? 1 : ((Number) e.get("parallelism")).intValue(),
                        formatsByModel(e.get("native"))));
            }
            return out;
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read " + file, e);
        }
    }

    private static String require(Map<String, Object> e, String key, Path file) {
        Object v = e.get(key);
        if (v == null) throw new IllegalStateException("Case in " + file + " has no '" + key + "'");
        return String.valueOf(v);
    }

    /** A case's {@code native} map, model to format, or empty when it has none. */
    @SuppressWarnings("unchecked")
    private static Map<String, String> formatsByModel(Object v) {
        if (v == null) return Map.of();
        Map<String, String> out = new java.util.LinkedHashMap<>();
        for (Map.Entry<Object, Object> e : ((Map<Object, Object>) v).entrySet()) {
            out.put(String.valueOf(e.getKey()), String.valueOf(e.getValue()));
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static List<String> strings(Object v, List<String> fallback) {
        if (v == null) return fallback;
        List<String> out = new ArrayList<>();
        for (Object o : (List<Object>) v) out.add(String.valueOf(o));
        return out;
    }
}
