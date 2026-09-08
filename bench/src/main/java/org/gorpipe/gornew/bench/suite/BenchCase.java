package org.gorpipe.gornew.bench.suite;

import java.util.List;

/**
 * One benchmark case as it is written in {@code cases/*.yml}.
 *
 * A case is a query shape, not a single measurement: it names the dataset shapes and file formats
 * it should be run against, and the runner expands it into one variant per combination. That is
 * what keeps the corpus honest about data — the same query is measured over uniform, wide,
 * null-heavy, unicode, long-string and skewed data rather than over one convenient table.
 *
 * {@code ${DS}} in the query is replaced with the dataset file for the variant.
 */
public record BenchCase(String id,
                        String behavior,
                        String query,
                        List<String> shapes,
                        List<String> formats,
                        List<String> models,
                        boolean render,
                        int parallelism) {

    /** The query with {@code ${DS}} bound to a dataset file name. */
    public String queryFor(String datasetFile) {
        return query.replace("${DS}", datasetFile);
    }

    /** Identifier of one measurement: the case, the data shape and the file format. */
    public static String variantId(String shape, String format) {
        return shape + "." + format;
    }
}
