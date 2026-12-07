package org.gorpipe.gor.driver.providers.stream.datatypes;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.prometheus.metrics.core.metrics.Counter;
import org.gorpipe.gor.session.GorSession;
import org.gorpipe.gor.session.ProjectContext;
import org.gorpipe.gor.table.util.PathUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Dictionary reloads in the dictionary drivers (ENGKNOW-4386): how often a dictionary table is loaded (read and
 * parsed) to answer a query, per project and dictionary type.
 *
 * <p>A cached .gord table is loaded once until its file changes, so a reload is the first query that uses a table
 * instance.  A .nord table is built for every query, so every .nord read is a reload.  Dictionaries in the query
 * cache (pgor / partgor results) are not counted.  Labels are low-cardinality: the project name, not the dictionary
 * path.
 */
public final class DictionaryReloadMetrics {

    private static final Logger log = LoggerFactory.getLogger(DictionaryReloadMetrics.class);

    public static final String GORD = "gord";
    public static final String NORD = "nord";

    // prometheus-metrics appends _total to counters on exposition.
    static final Counter RELOADS = Counter.builder()
            .name("gor_dictionary_reloads")
            .help("Dictionary tables loaded (read and parsed) by the dictionary drivers")
            .labelNames("project", "type")
            .register();

    static final Counter SECONDS = Counter.builder()
            .name("gor_dictionary_reload_seconds")
            .help("Time to load a dictionary table and make the first selection from it")
            .labelNames("project", "type")
            .register();

    /** Table instances already counted, by identity; a reloaded table is a new instance. */
    private static final Cache<Object, Boolean> SEEN = Caffeine.newBuilder().weakKeys().build();

    private DictionaryReloadMetrics() {}

    /**
     * True the first time {@code table} is seen: concurrent queries (pgor partitions) that share a cached table
     * count its load once.
     */
    public static boolean firstUse(Object table) {
        return SEEN.asMap().putIfAbsent(table, Boolean.TRUE) == null;
    }

    /**
     * True if {@code path} is in the session's query cache folder (a pgor / partgor result dictionary).
     */
    public static boolean inQueryCache(GorSession session, String path) {
        try {
            ProjectContext context = session != null ? session.getProjectContext() : null;
            String cacheDir = context != null ? context.getCacheDir() : null;
            if (cacheDir == null || cacheDir.isEmpty() || path == null) {
                return false;
            }
            String root = context.getProjectRoot();
            String cache = PathUtils.normalize(PathUtils.resolve(root, cacheDir));
            String file = PathUtils.normalize(PathUtils.resolve(root, path));
            return file.startsWith(PathUtils.markAsFolder(cache));
        } catch (RuntimeException e) {
            log.debug("Could not check whether {} is in the query cache", path, e);
            return false;
        }
    }

    /**
     * Record one reload.  Never throws: metrics must not fail a query.
     */
    public static void reload(GorSession session, String type, long nanos) {
        try {
            String project = session != null && session.getProjectContext() != null
                    ? session.getProjectContext().getProjectName() : null;
            String label = project != null ? project : "";
            RELOADS.labelValues(label, type).inc();
            SECONDS.labelValues(label, type).inc(nanos / 1e9);
        } catch (RuntimeException e) {
            log.debug("Could not record dictionary reload metrics", e);
        }
    }

    /**
     * Reloads recorded so far for {@code project} and {@code type}.
     */
    public static double reloads(String project, String type) {
        return RELOADS.labelValues(project, type).get();
    }
}
