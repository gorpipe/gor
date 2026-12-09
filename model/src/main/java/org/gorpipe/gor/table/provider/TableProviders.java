package org.gorpipe.gor.table.provider;

import com.github.benmanes.caffeine.cache.AsyncCache;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.gorpipe.exceptions.GorUserException;
import org.gorpipe.gor.model.FileReader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Registry of {@link TableReadProvider}s and the entry point the dictionary readers use to ask them.
 *
 * <p>An empty result means "read the table file", which is what GOR does when no provider is registered (the
 * default): then nothing is resolved, cached or called.
 *
 * <p>Before a provider is asked, the table path is resolved by the query's file reader, so its access checks apply as
 * they do for the file read.  A query's selections are cached for {@value #DEFAULT_CACHE_SECONDS} s by request id,
 * table and selection, so the partitions of a pgor and the steps of a query ask once while the table does not change.
 * A cached selection is dropped when a later ask in this process (any query's, a query cache signature included) has
 * seen another version of the table, so a request id that is reused after the table changed does not read the old
 * version under the new version's signature.  A query that is running when the table changes may then read its
 * remaining partitions from the new version, as the file read does.
 * The cache is bounded by the number of selected sources; a selection larger than the bound is not kept (each ask of
 * it goes to the provider, logged once per table).
 *
 * <p>Config (system properties):
 * <ul>
 *     <li>{@code gor.table.provider.enabled} (default true): false disables all providers.</li>
 *     <li>{@code gor.table.provider.timeout.ms} (default 5000): deadline passed to providers.</li>
 *     <li>{@code gor.table.provider.cache.seconds} (default {@value #DEFAULT_CACHE_SECONDS}): per-query cache time,
 *     0 disables it.</li>
 *     <li>{@code gor.table.provider.cache.max.sources} (default {@value #DEFAULT_CACHE_MAX_SOURCES}): bound of the
 *     per-query cache, in selected sources.</li>
 * </ul>
 */
public final class TableProviders {

    private static final Logger log = LoggerFactory.getLogger(TableProviders.class);

    public static final String ENABLED_PROPERTY = "gor.table.provider.enabled";
    public static final String TIMEOUT_PROPERTY = "gor.table.provider.timeout.ms";
    public static final String CACHE_SECONDS_PROPERTY = "gor.table.provider.cache.seconds";
    public static final long DEFAULT_CACHE_SECONDS = 60;
    public static final String CACHE_MAX_SOURCES_PROPERTY = "gor.table.provider.cache.max.sources";
    public static final long DEFAULT_CACHE_MAX_SOURCES = 200_000;

    private static final List<TableReadProvider> providers = new CopyOnWriteArrayList<>();
    private static volatile boolean loaded = false;

    // Test/debug only: rethrow provider failures instead of falling back to the file.
    private static volatile boolean strict = false;

    /** A cached answer and when the ask for it started (System.nanoTime). */
    private record Cached(Optional<TableSelection> selection, long askStart) {
        int weight() {
            return 1 + selection.map(s -> s.sources().size()).orElse(0);
        }
    }

    /** The latest version of a table seen by an ask, and when that ask started (System.nanoTime). */
    private record Seen(String versionId, long askStart) {}

    private static long cacheSeconds() {
        return Math.max(0, Long.getLong(CACHE_SECONDS_PROPERTY, DEFAULT_CACHE_SECONDS));
    }

    private static final long CACHE_MAX_SOURCES = Math.max(1, Long.getLong(CACHE_MAX_SOURCES_PROPERTY, DEFAULT_CACHE_MAX_SOURCES));

    // Futures, so concurrent asks (the partitions of a pgor) wait for the first one instead of all asking.
    private static final AsyncCache<String, Cached> queryCache = Caffeine.newBuilder()
            .expireAfterWrite(Duration.ofSeconds(cacheSeconds()))
            .maximumWeight(CACHE_MAX_SOURCES)
            .weigher((String key, Cached value) -> value.weight())
            .buildAsync();

    // Per table (resolved path and root): the latest version an ask has seen, to drop older cached selections.  Kept
    // longer than a cached selection can live (its ask may take up to the provider timeout before it is cached), and
    // for more tables than a minute of queries asks for (entries are small).
    private static final Cache<String, Seen> seenVersions = Caffeine.newBuilder()
            .expireAfterWrite(Duration.ofSeconds(cacheSeconds()).plusMillis(timeoutMs()))
            .maximumSize(100_000)
            .build();

    // Tables whose selection was too large to cache, logged once.
    private static final Cache<String, Boolean> tooLargeLogged = Caffeine.newBuilder()
            .expireAfterWrite(Duration.ofHours(1))
            .maximumSize(1_000)
            .build();

    private static final AtomicLong served = new AtomicLong();
    private static final AtomicLong notServed = new AtomicLong();
    private static final AtomicLong errors = new AtomicLong();
    private static final AtomicLong userErrors = new AtomicLong();
    private static final AtomicLong cacheHits = new AtomicLong();

    private TableProviders() {}

    /**
     * Ask the providers for a selection.
     *
     * @param requestId query request id for the per-query cache, or null to not cache.
     * @return the selection from the first provider that serves the table, or empty to read the table file.
     * @throws GorUserException the query's own error, from the access checks or a provider.
     */
    public static Optional<TableSelection> select(String path, FileReader fileReader, Set<String> tags,
                                                  boolean allowBucketAccess, boolean silentTagFilter, String requestId) {
        if (!isActive(path)) {
            return Optional.empty();
        }
        TableSelectRequest request = request(path, fileReader, tags, allowBucketAccess, silentTagFilter);
        if (!isQueryRequestId(requestId) || cacheSeconds() <= 0) {
            return ask(request, System.nanoTime());
        }
        String table = tableKey(request);
        String key = String.join("\u0001", requestId, table, tagKey(tags), String.valueOf(allowBucketAccess),
                String.valueOf(silentTagFilter));
        while (true) {
            CompletableFuture<Cached> mine = new CompletableFuture<>();
            CompletableFuture<Cached> first = queryCache.asMap().putIfAbsent(key, mine);
            if (first != null) {
                Cached cached;
                try {
                    cached = first.join();
                } catch (CompletionException e) {
                    throw e.getCause() instanceof RuntimeException re ? re : e;
                }
                if (isOutdated(table, cached)) {
                    // Another version was seen after this one was selected: ask again (one ask, the others wait).
                    queryCache.asMap().remove(key, first);
                    continue;
                }
                cacheHits.incrementAndGet();
                return cached.selection();
            }
            long askStart = System.nanoTime();
            try {
                Optional<TableSelection> selection = ask(request, askStart);
                Cached cached = new Cached(selection, askStart);
                if (cached.weight() > CACHE_MAX_SOURCES && tooLargeLogged.asMap().putIfAbsent(table, true) == null) {
                    log.warn("Table {} selection has {} sources, more than the provider cache holds ({}): each ask of it "
                            + "goes to the provider (set {})", request.path(), cached.weight() - 1, CACHE_MAX_SOURCES,
                            CACHE_MAX_SOURCES_PROPERTY);
                }
                mine.complete(cached);
                return selection;
            } catch (RuntimeException | Error e) {
                // The query's error (or strict mode): the waiting asks get it too, a later ask tries again.
                mine.completeExceptionally(e);
                queryCache.asMap().remove(key, mine);
                throw e;
            }
        }
    }

    /** The table of a request: resolved path and the reader's root. */
    private static String tableKey(TableSelectRequest request) {
        return request.resolvedPath() + "\u0001" + request.fileReader().getCommonRoot();
    }

    /** Record the version an ask that started at {@code askStart} has seen; a later-started ask's version wins. */
    private static void seen(TableSelectRequest request, String versionId, long askStart) {
        if (versionId == null || cacheSeconds() <= 0) {
            return;
        }
        seenVersions.asMap().merge(tableKey(request), new Seen(versionId, askStart),
                (old, now) -> now.askStart() - old.askStart() >= 0 ? now : old);
    }

    /** An ask that started after the cached one has seen another version of the table. */
    private static boolean isOutdated(String table, Cached cached) {
        Seen seen = seenVersions.getIfPresent(table);
        return seen != null && cached.selection().isPresent()
                && seen.askStart() - cached.askStart() > 0
                && !seen.versionId().equals(cached.selection().get().versionId());
    }

    /** Request ids shared by unrelated queries (CLI and default sessions use "-1") must not share selections. */
    private static boolean isQueryRequestId(String requestId) {
        return requestId != null && !requestId.isEmpty() && !"-1".equals(requestId);
    }

    /** Tags as a key: sorted, joined with a character tags do not contain (a tag may contain a comma). */
    public static String tagKey(Set<String> tags) {
        return tags != null ? String.join("\u0001", new TreeSet<>(tags)) : "\u0000";
    }

    /**
     * The version id of the table, from the first provider that serves it, for query cache signatures.
     *
     * @return the version id, or empty to sign the table file.
     */
    public static Optional<String> versionId(String path, FileReader fileReader, Set<String> tags) {
        if (!isActive(path)) {
            return Optional.empty();
        }
        TableSelectRequest request = request(path, fileReader, tags, true, true);
        long askStart = System.nanoTime();
        for (TableReadProvider provider : getProviders()) {
            try {
                Optional<String> version = provider.versionId(request);
                if (version != null && version.isPresent()) {
                    seen(request, version.get(), askStart);
                    return version;
                }
            } catch (GorUserException e) {
                userErrors.incrementAndGet();
                throw e;
            } catch (Exception | LinkageError e) {
                failed(provider, request, 0, e);
            }
        }
        return Optional.empty();
    }

    /**
     * A provider may be asked for the table at {@code path}: providers are enabled and registered, and the path is
     * not excluded.
     */
    public static boolean isActive(String path) {
        return isEnabled() && path != null && !isExcludedPath(path) && !getProviders().isEmpty();
    }

    /** Resolve the path with the query's file reader: its access checks apply before a provider is asked. */
    private static TableSelectRequest request(String path, FileReader fileReader, Set<String> tags,
                                              boolean allowBucketAccess, boolean silentTagFilter) {
        String resolved = fileReader.resolveUrl(path).getFullPath();
        return new TableSelectRequest(path, resolved, fileReader, tags, allowBucketAccess, silentTagFilter, timeoutMs());
    }

    private static Optional<TableSelection> ask(TableSelectRequest request, long askStart) {
        for (TableReadProvider provider : getProviders()) {
            long start = System.nanoTime();
            try {
                Optional<TableSelection> selection = provider.select(request);
                if (selection != null && selection.isPresent()) {
                    served.incrementAndGet();
                    seen(request, selection.get().versionId(), askStart);
                    log.debug("Table {} served by provider {} in {} ms ({} sources, version {})",
                            request.path(), provider.getName(), (System.nanoTime() - start) / 1_000_000,
                            selection.get().sources().size(), selection.get().versionId());
                    return selection;
                }
            } catch (GorUserException e) {
                userErrors.incrementAndGet();
                throw e;
            } catch (Exception | LinkageError e) {
                failed(provider, request, start, e);
            }
        }
        notServed.incrementAndGet();
        log.debug("Table {} not served by any provider, reading the table file", request.path());
        return Optional.empty();
    }

    private static void failed(TableReadProvider provider, TableSelectRequest request, long start, Throwable e) {
        errors.incrementAndGet();
        if (strict) {
            // Test/debug only: surface provider failures instead of silently reading the file.
            throw e instanceof RuntimeException re ? re : new IllegalStateException(e);
        }
        log.warn("Table provider {} failed for {} after {} ms, reading the table file instead: {}",
                provider.getName(), request.path(), start > 0 ? (System.nanoTime() - start) / 1_000_000 : 0, e.toString());
        log.debug("Table provider failure", e);
    }

    public static boolean isEnabled() {
        return Boolean.parseBoolean(System.getProperty(ENABLED_PROPERTY, "true"));
    }

    public static long timeoutMs() {
        return Long.getLong(TIMEOUT_PROPERTY, 5000L);
    }

    /** Paths never offered to providers: in-memory tables. */
    static boolean isExcludedPath(String path) {
        return path.toLowerCase().startsWith("mem:");
    }

    /** Register a provider (in addition to the ones found with ServiceLoader).  Mainly for tests. */
    public static void register(TableReadProvider provider) {
        ensureLoaded();
        providers.add(provider);
        queryCache.synchronous().invalidateAll();
        seenVersions.invalidateAll();
        log.info("Registered table provider {}", provider.getName());
    }

    public static void unregister(TableReadProvider provider) {
        providers.remove(provider);
        queryCache.synchronous().invalidateAll();
        seenVersions.invalidateAll();
    }

    public static List<TableReadProvider> getProviders() {
        ensureLoaded();
        record Ranked(TableReadProvider provider, int priority, String name) {}
        List<Ranked> ranked = new ArrayList<>();
        for (TableReadProvider p : providers) {
            try {
                // A provider that can not even say whether it is enabled is skipped: it must not fail queries.
                if (p.isEnabled()) ranked.add(new Ranked(p, p.getPriority(), String.valueOf(p.getName())));
            } catch (Exception | LinkageError e) {
                log.warn("Skipping table provider {}: {}", p.getClass().getName(), e.toString());
            }
        }
        ranked.sort(Comparator.comparingInt(Ranked::priority).thenComparing(Ranked::name));
        return ranked.stream().map(Ranked::provider).toList();
    }

    public static long getServedCount() {
        return served.get();
    }

    public static long getNotServedCount() {
        return notServed.get();
    }

    public static long getErrorCount() {
        return errors.get();
    }

    public static long getUserErrorCount() {
        return userErrors.get();
    }

    public static long getCacheHitCount() {
        return cacheHits.get();
    }

    /** Test/debug only: when true, provider failures are rethrown instead of falling back to the table file. */
    public static void setStrict(boolean value) {
        strict = value;
    }

    public static void resetCounters() {
        served.set(0);
        notServed.set(0);
        errors.set(0);
        userErrors.set(0);
        cacheHits.set(0);
        queryCache.synchronous().invalidateAll();
        seenVersions.invalidateAll();
        tooLargeLogged.invalidateAll();
    }

    private static void ensureLoaded() {
        if (!loaded) {
            synchronized (TableProviders.class) {
                if (!loaded) {
                    try {
                        Iterator<TableReadProvider> it = ServiceLoader.load(TableReadProvider.class).iterator();
                        while (it.hasNext()) {
                            try {
                                TableReadProvider p = it.next();
                                providers.add(p);
                                log.info("Loaded table provider {}", p.getClass().getName());
                            } catch (ServiceConfigurationError | LinkageError e) {
                                // A provider that can not be loaded is left out; the others still load.
                                log.warn("Could not load a table provider, leaving it out: {}", e.toString());
                            }
                        }
                    } catch (Exception | ServiceConfigurationError | LinkageError e) {
                        log.warn("Could not load table providers, reading table files only: {}", e.toString());
                    } finally {
                        loaded = true;
                    }
                }
            }
        }
    }
}
