package org.gorpipe.gor.driver.providers.stream.datatypes.gord;

import org.gorpipe.exceptions.GorResourceException;
import org.gorpipe.exceptions.GorSystemException;
import org.gorpipe.gor.driver.meta.DictionarySourceReference;
import org.gorpipe.gor.driver.meta.DictionaryOptions;
import org.gorpipe.gor.driver.providers.stream.datatypes.DictionaryReloadMetrics;
import org.gorpipe.gor.model.DriverBackedFileReader;
import org.gorpipe.gor.model.FileReader;
import org.gorpipe.gor.model.GenomicIterator;
import org.gorpipe.gor.model.GenomicIteratorAdapterBase;
import org.gorpipe.gor.model.GorOptions;
import org.gorpipe.gor.model.Row;
import org.gorpipe.gor.model.SourceRef;
import org.gorpipe.gor.session.GorSession;
import org.gorpipe.gor.table.TableHeader;
import org.gorpipe.gor.table.dictionary.DictionaryEntry;
import org.gorpipe.gor.table.dictionary.gor.GorDictionaryCache;
import org.gorpipe.gor.table.dictionary.gor.GorDictionaryEntry;
import org.gorpipe.gor.table.dictionary.gor.GorDictionaryTable;
import org.gorpipe.gor.table.dictionary.gor.GorDictionaryTableMeta;
import org.gorpipe.gor.table.provider.SelectedSource;
import org.gorpipe.gor.table.provider.TableProviders;
import org.gorpipe.gor.table.provider.TableSelection;
import org.gorpipe.gor.table.util.GenomicRange;
import org.gorpipe.gor.table.util.PathUtils;

import java.util.AbstractSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinWorkerThread;
import java.util.function.Supplier;

/**
 * Reads a .gord dictionary: selects the entries for the read options from the table classes and merges them.
 *
 * <p>Entries are opened through the driver framework like any other source, so a nested dictionary entry is read
 * by another {@link GordReader}.
 */
public final class GordReader {

    private static final String DEFAULT_SOURCE_COLUMN = "Source";

    private GordReader() {}

    /**
     * Open the dictionary referenced by {@code reference} with its read options.
     */
    public static GenomicIterator iterator(DictionarySourceReference reference) {
        GorSession session = reference.getSession();
        FileReader fileReader = fileReader(reference);
        String path = reference.getUrl();
        DictionaryOptions options = reference.getOptions();

        // A table provider first, the table file otherwise.  Selecting may wait on table locks, storage or the
        // provider: let the seek pool add a thread meanwhile.
        Selection selection = blocking(() -> providerSelection(reference, fileReader)
                .map(served -> fromProvider(path, served, options, fileReader))
                .orElseGet(() -> select(path, options, fileReader, session)));

        String securityKey = reference.getSecurityContext();
        String commonRoot = fileReader.getCommonRoot();
        GorOptions entryOptions = GorOptions.forSources(session, path, options, selection.tags, selection.noLineFilter,
                selection.insertSource, selection.sourceColumnName, selection.tableHeader, securityKey, commonRoot);
        for (Entry e : selection.entries) {
            if (e.sourceInserted()) {
                // A bucket: the source column is in the file, rows of deleted entries are filtered out.
                entryOptions.addSource(new SourceRef(e.path(), e.alias(), null, null, e.startChr(), e.startPos(),
                        e.stopChr(), e.stopPos(), e.tags(), e.deletedTags(), true, securityKey, commonRoot));
            } else {
                entryOptions.addSource(e.path(), e.alias(), e.startChr(), e.startPos(), e.stopChr(), e.stopPos(), e.tags());
            }
        }
        GenomicIterator iterator = entryOptions.getIterator();
        // The merge may have inserted a source column without this dictionary asking for one (a tagged nested
        // dictionary): keep that.
        iterator.setSourceAlreadyInserted(selection.insertSource || iterator.isSourceAlreadyInserted());
        return selection.headerOnly ? new HeaderOnlyIterator(iterator) : iterator;
    }

    /**
     * One selected entry of the table.
     *
     * @param path           entry path, relative to the project or absolute.
     * @param sourceInserted true for a bucket: the source column is inside the file.
     * @param deletedTags    for a bucket, tags of deleted entries whose rows are still in it.
     */
    private record Entry(String path, String alias, String startChr, int startPos, String stopChr, int stopPos,
                         Set<String> tags, Collection<String> deletedTags, boolean sourceInserted) {}

    /**
     * @param headerOnly nothing was selected and the line filter is off or the tag set is empty: the entries are read
     *                   for their header only.
     */
    private record Selection(List<Entry> entries, Set<String> tags, boolean noLineFilter,
                             boolean insertSource, String sourceColumnName, String tableHeader, boolean headerOnly) {}

    private static Selection select(String path, DictionaryOptions options, FileReader fileReader, GorSession session) {
        GorDictionaryTable table = GorDictionaryCache.dictCache.getTable(path, fileReader);
        if (!fileReader.exists(table.getPath())) {
            // Same message as for a missing dictionary (the driver checks that it exists before it is read).
            throw new GorResourceException("Input source does not exist: " + path, path);
        }
        long start = System.nanoTime();

        boolean noLineFilter = options.noLineFilter() || !table.getLineFilter();
        Set<String> tags = options.tags() != null ? new HashSet<>(options.tags()) : null;
        List<? extends DictionaryEntry> selected = table.getOptimizedLines(tags, options.allowBucketAccess(), options.silentTagFilter());
        // A new table instance (first use, or its file changed) was loaded by the selection.  Counted once it succeeded,
        // so a failed first selection does not hide the load of a later one.  Dictionaries in the query cache (pgor /
        // partgor results) are query output, not reloads.
        if (!DictionaryReloadMetrics.inQueryCache(session, table.getPath()) && DictionaryReloadMetrics.firstUse(table)) {
            DictionaryReloadMetrics.reload(session, DictionaryReloadMetrics.GORD, System.nanoTime() - start);
        }

        Set<String> activeTags = table.getAllActiveTags();
        if (tags == null && table.hasDeletedEntries()) {
            // Rows of deleted entries are still in the buckets: select the active tags so they are filtered out.
            tags = new HashSet<>(activeTags);
        }

        // Nothing selected (silent or empty tag filter): read the first active entry for its header.  The line filter
        // decides which of its rows the tag filter keeps; without the line filter, or with no tags to keep, none.
        boolean headerOnly = selected.isEmpty() && (noLineFilter || (tags != null && tags.isEmpty()));
        if (selected.isEmpty()) {
            DictionaryEntry first = firstActive(table);
            selected = first != null ? List.of(first) : List.of();
        }

        boolean insertSource = options.sourceColumnName() != null
                || (!noLineFilter && (options.tags() != null || !activeTags.isEmpty()));
        String sourceColumnName = options.sourceColumnName() != null ? options.sourceColumnName()
                : table.getProperty(GorDictionaryTableMeta.HEADER_SOURCE_COLUMN_KEY);
        String columns = table.getProperty(TableHeader.HEADER_COLUMNS_KEY);

        String contentRoot = table.getContentRootPath();
        String projectPath = table.getProjectPath();
        boolean remote = isRemote(path, table.getPath(), contentRoot);
        List<Entry> entries = new ArrayList<>(selected.size());
        for (DictionaryEntry e : selected) {
            String written = e.getContentRelative();
            checkEntryPath(remote, written, path);
            String content = PathUtils.relativize(projectPath, PathUtils.resolve(contentRoot, written));
            Set<String> entryTags = new TagSet(e.getTags());
            Collection<String> deletedTags = e.isSourceInserted()
                    ? table.getBucketDeletedFiles(PathUtils.getFileName(e.getContent())) : null;
            if (e instanceof GorDictionaryEntry ge && ge.getRange() != null) {
                // As written: unset values stay null / -1, so a range without a stop is open-ended.
                GenomicRange r = ge.getRange();
                entries.add(new Entry(content, e.getAlias(), r.getStartChr(), r.getStartPosAsSet(),
                        r.getStopChrAsSet(), r.getStopPosAsSet(), entryTags, deletedTags, e.isSourceInserted()));
            } else {
                // Buckets have no range.
                entries.add(new Entry(content, e.getAlias(), null, -1, null, -1, entryTags,
                        deletedTags, e.isSourceInserted()));
            }
        }
        return new Selection(entries, tags, noLineFilter, insertSource,
                sourceColumnName != null ? sourceColumnName : DEFAULT_SOURCE_COLUMN,
                columns != null ? columns.replace(',', '\t') : null, headerOnly);
    }

    /** The header (and source column state) of the entries, no rows. */
    private static final class HeaderOnlyIterator extends GenomicIteratorAdapterBase {
        HeaderOnlyIterator(GenomicIterator it) {
            super(it);
        }

        @Override
        public boolean seek(String chr, int pos) {
            return false;
        }

        @Override
        public boolean seek(String chr, int pos, int end) {
            return false;
        }

        @Override
        public boolean hasNext() {
            return false;
        }

        @Override
        public Row next() {
            throw new NoSuchElementException();
        }

        // Steps that would run inside the entries run on the (empty) rows instead.
        @Override
        public boolean pushdownGor(String gor) {
            return false;
        }

        @Override
        public boolean pushdownWrite(String write) {
            return false;
        }
    }

    /**
     * Read-only set view of an entry's tags, without copying them: a bucket carries the tags of all its entries, and a
     * pgor query selects the same buckets in every partition.
     */
    private static final class TagSet extends AbstractSet<String> {
        private final String[] tags;
        private Set<String> lookup;   // Built on the first contains (the tag check mostly iterates).

        TagSet(String[] tags) {
            this.tags = tags;
        }

        @Override
        public boolean contains(Object o) {
            if (lookup == null) {
                lookup = new HashSet<>(Arrays.asList(tags));
            }
            return lookup.contains(o);
        }

        @Override
        public Iterator<String> iterator() {
            return Arrays.asList(tags).iterator();
        }

        @Override
        public int size() {
            return tags.length;
        }
    }

    /** The same selection as {@link #select}, from a provider's selection. */
    private static Selection fromProvider(String path, TableSelection served, DictionaryOptions options, FileReader fileReader) {
        boolean noLineFilter = options.noLineFilter()
                || !Boolean.parseBoolean(served.getProperty(GorDictionaryTableMeta.HEADER_LINE_FILTER_KEY, "true"));
        Set<String> tags = options.tags() != null ? new HashSet<>(options.tags()) : null;
        if (tags == null && served.hasDeletedEntries()) {
            tags = new HashSet<>(served.allActiveTags());
        }
        boolean insertSource = options.sourceColumnName() != null
                || (!noLineFilter && (options.tags() != null || served.hasActiveTags()));
        String sourceColumnName = options.sourceColumnName() != null ? options.sourceColumnName()
                : served.getProperty(GorDictionaryTableMeta.HEADER_SOURCE_COLUMN_KEY);
        String columns = served.getProperty(TableHeader.HEADER_COLUMNS_KEY);

        // Nothing selected: the provider returns the first active entry (see TableReadProvider), read for its header
        // when the line filter is off or there are no tags to keep (as for the file path).
        boolean headerOnly = options.tags() != null && (noLineFilter || options.tags().isEmpty())
                && served.sources().stream().noneMatch(source -> selectedBy(source, options.tags()));

        String projectPath = fileReader.getCommonRoot() != null ? fileReader.getCommonRoot() : PathUtils.getCurrentAbsolutePath();
        List<Entry> entries = new ArrayList<>(served.sources().size());
        boolean remote = isRemote(path, served.rootPath());
        for (SelectedSource source : served.sources()) {
            checkEntryPath(remote, source.content(), path);
            String content = PathUtils.relativize(projectPath, PathUtils.resolve(served.rootPath(), source.content()));
            entries.add(new Entry(content, source.alias(), source.startChr(), source.startPos(),
                    source.stopChr(), source.stopPos(), new TagSet(source.tags()), source.bucketDeletedTags(),
                    source.sourceInserted()));
        }
        return new Selection(entries, tags, noLineFilter, insertSource,
                sourceColumnName != null ? sourceColumnName : DEFAULT_SOURCE_COLUMN,
                columns != null ? columns.replace(',', '\t') : null, headerOnly);
    }

    /**
     * A remote dictionary must not read local files (the legacy {@code Dictionary.resetFilePath} refused them too).
     * Remote as the query named it, as read, or where its entries resolve (a link's target, a provider's root).
     */
    private static boolean isRemote(String... paths) {
        for (String p : paths) {
            if (p != null && !PathUtils.isLocal(p)) {
                return true;
            }
        }
        return false;
    }

    /** Refuses an absolute local entry path, as written in the dictionary, in a remote dictionary. */
    private static void checkEntryPath(boolean remote, String written, String dictionary) {
        if (remote && PathUtils.isLocal(written) && PathUtils.isAbsolutePath(written)) {
            throw new GorResourceException("Local paths in remote dictionaries not allowed: " + written, dictionary);
        }
    }

    /** The source carries one of the requested tags: its tags, or its alias when it has none. */
    private static boolean selectedBy(SelectedSource source, Collection<String> requested) {
        String[] tags = source.tags();
        if (tags != null && tags.length > 0) {
            for (String tag : tags) {
                if (requested.contains(tag)) {
                    return true;
                }
            }
            return false;
        }
        return source.alias() != null && requested.contains(source.alias());
    }

    private static DictionaryEntry firstActive(GorDictionaryTable table) {
        for (GorDictionaryEntry e : table.getEntries()) {
            if (!e.isDeleted()) {
                return e;
            }
        }
        return null;
    }

    /**
     * Run {@code task}; on a ForkJoin worker as a managed block, so the pool can add a thread while it waits on
     * locks or I/O.
     */
    /** The query's file reader, or a reader of its own for a read outside a query session. */
    private static FileReader fileReader(DictionarySourceReference reference) {
        GorSession session = reference.getSession();
        return session != null ? session.getProjectContext().getFileReader()
                : new DriverBackedFileReader(reference.getSecurityContext(), reference.getCommonRoot(), reference.queryTime);
    }

    /** A table provider's selection for the read, asked with the read's options and request id. */
    private static java.util.Optional<TableSelection> providerSelection(DictionarySourceReference reference,
                                                                        FileReader fileReader) {
        GorSession session = reference.getSession();
        DictionaryOptions options = reference.getOptions();
        return TableProviders.select(reference.getUrl(), fileReader, options.tags(), options.allowBucketAccess(),
                options.silentTagFilter(), session != null ? session.getRequestId() : null);
    }

    /**
     * A table provider serves the dictionary (a table without a file may be served).  Asked as the read asks, so in a
     * query the read reuses the answer.
     */
    static boolean isServedByProvider(DictionarySourceReference reference) {
        return TableProviders.isActive(reference.getUrl())
                && blocking(() -> providerSelection(reference, fileReader(reference)).isPresent());
    }

    private static <T> T blocking(Supplier<T> task) {
        if (!(Thread.currentThread() instanceof ForkJoinWorkerThread)) {
            return task.get();
        }
        var blocker = new ForkJoinPool.ManagedBlocker() {
            T result;
            RuntimeException error;
            boolean done;

            @Override
            public boolean block() {
                try {
                    result = task.get();
                } catch (RuntimeException e) {
                    error = e;
                }
                done = true;
                return true;
            }

            @Override
            public boolean isReleasable() {
                return done;
            }
        };
        try {
            ForkJoinPool.managedBlock(blocker);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new GorSystemException("Interrupted while reading dictionary", e);
        }
        if (blocker.error != null) {
            throw blocker.error;
        }
        return blocker.result;
    }
}
