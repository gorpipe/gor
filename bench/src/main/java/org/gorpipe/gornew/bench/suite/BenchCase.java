package org.gorpipe.gornew.bench.suite;

import java.util.Map;

import java.util.List;

/**
 * One benchmark case as it is written in {@code cases/*.yml}.
 *
 * A case is a query shape, not a single measurement: it names the dataset shapes and file formats
 * it should be run against, and the runner expands it into one variant per combination. That is
 * what keeps the corpus honest about data — the same query is measured over uniform, wide,
 * null-heavy, unicode, long-string and skewed data rather than over one convenient table.
 *
 * {@code ${DS}} in the query is replaced with the dataset file for the variant — in a native case,
 * with each model's own file. A native case may also write: {@code ${OUT}} is a file of each
 * model's own format, so the query goes from a native file through GOR and back to one.
 *
 * A case marked {@code timing: true} is also run by the timing tier, at a million rows, where
 * time is long enough to be compared.
 */
public record BenchCase(String id,
                        String behavior,
                        String query,
                        List<String> shapes,
                        List<String> formats,
                        List<String> models,
                        List<String> seeks,
                        int parallelism,
                        Map<String, String> nativeFormats,
                        boolean timing) {

    /** The format a native variant is named after: each model reads its own. */
    public static final String NATIVE = "native";

    /** A case read in the formats given, without per-model formats. */
    public BenchCase(String id, String behavior, String query, List<String> shapes,
                     List<String> formats, List<String> models, List<String> seeks,
                     int parallelism) {
        this(id, behavior, query, shapes, formats, models, seeks, parallelism, Map.of(), false);
    }

    /** This case over only the shapes and formats given, as the timing tier runs it. */
    public BenchCase narrowedTo(List<String> shapes, List<String> formats) {
        return new BenchCase(id, behavior, query, shapes, formats, models, seeks, parallelism, nativeFormats, timing);
    }

    /**
     * Whether each model reads the data in a format of its own — GORZ for old gorpipe and the
     * line model, an Arrow file for Arrow — rather than all of them reading the same file. Such
     * a case has one variant per shape, named {@link #NATIVE}.
     */
    public boolean isNative() {
        return !nativeFormats.isEmpty();
    }

    /** The format part of this case's variant names: its formats, or {@link #NATIVE} alone. */
    public List<String> variantFormats() {
        return isNative() ? List.of(NATIVE) : formats;
    }

    /** The query with {@code ${DS}} bound to a dataset file name. */
    public String queryFor(String datasetFile) {
        return query.replace("${DS}", datasetFile);
    }

    /**
     * The queries one measured iteration runs.
     *
     * Normally one. A case with {@code seeks} runs the query once per range, with {@code ${RANGE}}
     * bound to each — which is what a workload of lookups against one file looks like, and what
     * separates a source that can seek from one that reads the whole file every time.
     */
    public List<String> queriesFor(String datasetFile) {
        String bound = queryFor(datasetFile);
        if (seeks.isEmpty()) return List.of(bound);
        return seeks.stream().map(range -> bound.replace("${RANGE}", range)).toList();
    }

    /** Identifier of one measurement: the case, the data shape and the file format. */
    public static String variantId(String shape, String format) {
        return shape + "." + format;
    }
}
