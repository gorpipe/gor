package org.gorpipe.gor.table.view;

import org.gorpipe.gor.table.dictionary.DictionaryEntry;
import org.gorpipe.gor.table.dictionary.DictionaryTableReader;
import org.gorpipe.gor.table.dictionary.gor.GorDictionaryEntry;
import org.gorpipe.gor.table.provider.SelectedSource;
import org.gorpipe.gor.table.util.GenomicRange;
import org.gorpipe.gor.table.util.PathUtils;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;

/**
 * A selection from a table read with the table classes, as a {@link TableView}.  The entries are selected on the
 * first call of {@link #sources()}.
 */
public final class TableFileView implements TableView {

    private final DictionaryTableReader<? extends DictionaryEntry> table;
    private final Set<String> tags;
    private final boolean allowBucketAccess;
    private final boolean silentTagFilter;
    private final boolean headerFallback;
    private final String rootPath;

    private List<SelectedSource> sources;
    private boolean nothingSelected;

    private TableFileView(DictionaryTableReader<? extends DictionaryEntry> table, Set<String> tags, boolean allowBucketAccess,
                          boolean silentTagFilter, boolean headerFallback, String rootPath) {
        this.table = table;
        this.tags = tags;
        this.allowBucketAccess = allowBucketAccess;
        this.silentTagFilter = silentTagFilter;
        this.headerFallback = headerFallback;
        this.rootPath = rootPath;
    }

    /**
     * A .gord selection.  Entries resolve against the folder of the dictionary file; if nothing is selected the
     * first active entry is the only source.
     *
     * @param tags tags to select, null for all.
     */
    public static TableFileView gord(DictionaryTableReader<? extends DictionaryEntry> table, Set<String> tags,
                                     boolean allowBucketAccess, boolean silentTagFilter) {
        return new TableFileView(table, tags, allowBucketAccess, silentTagFilter, true, table.getContentRootPath());
    }

    /**
     * A .nord selection.  No buckets, entries resolve against the table root.
     *
     * @param tags tags to select, null for all.
     */
    public static TableFileView nord(DictionaryTableReader<? extends DictionaryEntry> table, Set<String> tags,
                                     boolean silentTagFilter) {
        return new TableFileView(table, tags, false, silentTagFilter, false, table.getRootPath());
    }

    @Override
    public String path() {
        return table.getPath();
    }

    @Override
    public String rootPath() {
        return rootPath;
    }

    @Override
    public String getProperty(String key) {
        return table.getProperty(key);
    }

    @Override
    public String configProperty(String key, String def) {
        return table.getConfigTableProperty(key, def);
    }

    @Override
    public String[] columns() {
        return table.getColumns();
    }

    @Override
    public synchronized List<SelectedSource> sources() {
        if (sources == null) {
            List<? extends DictionaryEntry> selected = table.getOptimizedLines(tags, allowBucketAccess, silentTagFilter);
            boolean empty = selected.isEmpty();
            if (empty && headerFallback) {
                DictionaryEntry first = firstActive();
                selected = first != null ? List.of(first) : List.of();
            }
            List<SelectedSource> result = new ArrayList<>(selected.size());
            for (DictionaryEntry e : selected) {
                result.add(source(e));
            }
            nothingSelected = empty;
            sources = result;
        }
        return sources;
    }

    @Override
    public synchronized boolean nothingSelected() {
        sources();
        return nothingSelected;
    }

    @Override
    public boolean hasDeletedEntries() {
        return table.hasDeletedEntries();
    }

    @Override
    public boolean hasActiveTags() {
        return !table.getAllActiveTags().isEmpty();
    }

    @Override
    public Set<String> allActiveTags() {
        return table.getAllActiveTags();
    }

    @Override
    public boolean loadedFromFile() {
        return table.isLoaded();
    }

    private SelectedSource source(DictionaryEntry e) {
        // A bucket: rows of its deleted entries are still in it.
        Collection<String> deletedTags = e.isSourceInserted()
                ? table.getBucketDeletedFiles(PathUtils.getFileName(e.getContent())) : null;
        if (e instanceof GorDictionaryEntry ge && ge.getRange() != null) {
            // As written: unset values stay null / -1, so a range without a stop is open-ended.
            GenomicRange r = ge.getRange();
            return new SelectedSource(e.getContentRelative(), e.getAlias(), e.getTags(), r.getStartChr(),
                    r.getStartPosAsSet(), r.getStopChrAsSet(), r.getStopPosAsSet(), e.isSourceInserted(), deletedTags);
        }
        // Buckets and .nord entries have no range.
        return new SelectedSource(e.getContentRelative(), e.getAlias(), e.getTags(), null, SelectedSource.NO_POS,
                null, SelectedSource.NO_POS, e.isSourceInserted(), deletedTags);
    }

    private DictionaryEntry firstActive() {
        for (DictionaryEntry e : table.getEntries()) {
            if (!e.isDeleted()) {
                return e;
            }
        }
        return null;
    }
}
