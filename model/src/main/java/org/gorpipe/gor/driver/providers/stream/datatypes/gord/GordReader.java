package org.gorpipe.gor.driver.providers.stream.datatypes.gord;

import org.gorpipe.exceptions.GorDataException;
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
import org.gorpipe.gor.model.NoSourceIterator;
import org.gorpipe.gor.model.Row;
import org.gorpipe.gor.model.SourceRef;
import org.gorpipe.gor.session.GorSession;
import org.gorpipe.gor.table.TableHeader;
import org.gorpipe.gor.table.dictionary.gor.GorDictionaryCache;
import org.gorpipe.gor.table.dictionary.gor.GorDictionaryTable;
import org.gorpipe.gor.table.dictionary.gor.GorDictionaryTableMeta;
import org.gorpipe.gor.table.provider.SelectedSource;
import org.gorpipe.gor.table.provider.TableProviders;
import org.gorpipe.gor.table.provider.TableSelection;
import org.gorpipe.gor.table.util.PathUtils;

import java.io.IOException;
import java.io.InputStream;
import java.util.AbstractSet;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinWorkerThread;
import java.util.function.Supplier;

/**
 * Reads a .gord dictionary: selects the sources for the read options (a {@link TableSelection}: a table provider's
 * selection or of the table file) and merges them.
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
        TableSelection view = blocking(() -> providerSelection(reference, fileReader)
                .orElseGet(() -> fileSelection(path, options, fileReader, session)));

        boolean noLineFilter = options.noLineFilter() || !view.lineFilter();
        Set<String> tags = options.tags() != null ? new HashSet<>(options.tags()) : null;
        if (tags == null && view.hasDeletedEntries()) {
            // Rows of deleted entries are still in the buckets: select the active tags so they are filtered out.
            tags = new HashSet<>(view.allActiveTags());
        }
        // Nothing selected (silent or empty tag filter): the view holds the first active entry, read for its header.
        // The line filter decides which of its rows the tag filter keeps; without the line filter, or with no tags
        // to keep, none.
        boolean headerOnly = (noLineFilter || (tags != null && tags.isEmpty())) && view.nothingSelected(options.tags());
        boolean insertSource = options.sourceColumnName() != null
                || (!noLineFilter && (options.tags() != null || view.hasActiveTags()));
        String sourceColumnName = options.sourceColumnName() != null ? options.sourceColumnName()
                : view.getProperty(GorDictionaryTableMeta.HEADER_SOURCE_COLUMN_KEY);
        String columns = view.getProperty(TableHeader.HEADER_COLUMNS_KEY);

        String securityKey = reference.getSecurityContext();
        String commonRoot = fileReader.getCommonRoot();
        GorOptions entryOptions = GorOptions.forSources(session, path, options, tags, noLineFilter, insertSource,
                sourceColumnName != null ? sourceColumnName : DEFAULT_SOURCE_COLUMN,
                columns != null ? columns.replace(',', '\t') : null, securityKey, commonRoot);

        String projectPath = commonRoot != null ? commonRoot : PathUtils.getCurrentAbsolutePath();
        boolean remote = isRemote(path, view.rootPath());
        for (SelectedSource source : view.sources()) {
            checkEntryPath(remote, source.content(), path);
            // Relative to the project or absolute.
            String content = PathUtils.relativize(projectPath, PathUtils.resolve(view.rootPath(), source.content()));
            Set<String> sourceTags = new TagSet(source.tags());
            if (source.sourceInserted()) {
                // A bucket: the source column is in the file, rows of deleted entries are filtered out.
                entryOptions.addSource(new SourceRef(content, source.alias(), null, null, source.startChr(),
                        source.startPos(), source.stopChr(), source.stopPos(), sourceTags,
                        source.bucketDeletedTags().isEmpty() ? null : source.bucketDeletedTags(),
                        true, securityKey, commonRoot));
            } else {
                entryOptions.addSource(content, source.alias(), source.startChr(), source.startPos(), source.stopChr(),
                        source.stopPos(), sourceTags);
            }
        }
        GenomicIterator iterator = entryOptions.getIterator();
        if (iterator instanceof NoSourceIterator) {
            // Nested, no entries and no columns: no source for the dictionary this one is nested in.
            return iterator;
        }
        // The merge may have inserted a source column without this dictionary asking for one (a tagged nested
        // dictionary): keep that.
        iterator.setSourceAlreadyInserted(insertSource || iterator.isSourceAlreadyInserted());
        return headerOnly ? new HeaderOnlyIterator(iterator) : iterator;
    }

    /** The selection from the table file, read with the table classes. */
    private static TableSelection fileSelection(String path, DictionaryOptions options, FileReader fileReader,
                                                GorSession session) {
        GorDictionaryTable table = GorDictionaryCache.dictCache.getTable(path, fileReader);
        if (!fileReader.exists(table.getPath())) {
            // Same message as for a missing dictionary (the driver checks that it exists before it is read).
            throw new GorResourceException("Input source does not exist: " + path, path);
        }
        long start = System.nanoTime();

        TableSelection selection = TableSelection.ofGord(table,
                options.tags() != null ? new HashSet<>(options.tags()) : null, options.allowBucketAccess(),
                options.silentTagFilter());
        // A new table instance (first use, or its file changed) was loaded by the selection.  Counted once it succeeded,
        // so a failed first selection does not hide the load of a later one.  Dictionaries in the query cache (pgor /
        // partgor results) are query output, not reloads.
        if (!DictionaryReloadMetrics.inQueryCache(session, table.getPath()) && DictionaryReloadMetrics.firstUse(table)) {
            DictionaryReloadMetrics.reload(session, DictionaryReloadMetrics.GORD, System.nanoTime() - start);
        }
        if (!options.nestedDictionary() && selection.sources().isEmpty() && isEmptyFile(fileReader, table.getPath())) {
            // Not a dictionary a write leaves (that always has a header), more likely a file cut short: reading it
            // as no rows would hide that.  Nested, it adds no source (as before nested dictionaries were opened).
            throw new GorDataException("Dictionary " + path + " has no active lines.");
        }
        if (isRemote(table.getPath())) {
            // Remote as read (a link's target).
            for (SelectedSource source : selection.sources()) {
                checkEntryPath(true, source.content(), path);
            }
        }
        return selection;
    }

    /** The file has no content at all (no header and no entries). */
    private static boolean isEmptyFile(FileReader fileReader, String path) {
        try (InputStream in = fileReader.getInputStream(path)) {
            return in.read() == -1;
        } catch (IOException e) {
            throw new GorResourceException("Could not read dictionary " + path, path, e);
        }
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

    /**
     * Run {@code task}; on a ForkJoin worker as a managed block, so the pool can add a thread while it waits on
     * locks or I/O.
     */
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
