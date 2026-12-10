package org.gorpipe.gor.table.provider;

import org.gorpipe.gor.table.TableHeader;
import org.gorpipe.gor.table.dictionary.DictionaryEntry;
import org.gorpipe.gor.table.dictionary.DictionaryTableMeta;
import org.gorpipe.gor.table.dictionary.DictionaryTableReader;
import org.gorpipe.gor.table.dictionary.gor.GorDictionaryEntry;
import org.gorpipe.gor.table.util.GenomicRange;
import org.gorpipe.gor.table.util.PathUtils;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Result of a table selection: what a query needs from a dictionary table.  A table provider answers with one,
 * without GOR reading the table file; the dictionary readers make one from the table file otherwise
 * ({@link #ofGord}, {@link #ofNord}), so they read both the same way.
 *
 * @param versionId         id of the table version the selection was made from.  Must change when the table changes
 *                          (query cache signatures use it).  Null for a selection GOR made from the table file.
 * @param rootPath          folder the entries' relative content paths are relative to, as the table classes resolve
 *                          them: for a .gord its content root (for a versioned table folder, the folder of the linked
 *                          dictionary file), for a .nord its root.
 * @param properties        effective table header properties (SOURCE_COLUMN, COLUMNS, LINE_FILTER,
 *                          VALIDATE_FILES, ...), as the table classes' getProperty returns them.
 * @param columns           table columns (may be empty if unknown).  Required for a .nord with no sources selected:
 *                          without them there is no header, and GOR reads the table file instead.
 * @param sources           selected sources, in the order the table classes select them.  A bucket is one source with
 *                          {@link SelectedSource#sourceInserted()} true.
 * @param hasDeletedEntries the table has deleted entries (their rows are still in buckets).
 * @param hasActiveTags     the table has at least one active tag or alias (a dictionary without tags adds no source
 *                          column).
 * @param allActiveTags     all active tags of the table.  Required when the request has no tags and
 *                          {@code hasDeletedEntries} is true (bucket rows are then filtered by tag); may be empty
 *                          otherwise.
 */
public record TableSelection(String versionId,
                             String rootPath,
                             Map<String, String> properties,
                             String[] columns,
                             List<SelectedSource> sources,
                             boolean hasDeletedEntries,
                             boolean hasActiveTags,
                             Set<String> allActiveTags) {

    public TableSelection {
        properties = properties != null ? properties : Collections.emptyMap();
        columns = columns != null ? columns : new String[0];
        sources = sources != null ? sources : Collections.emptyList();
        allActiveTags = allActiveTags != null ? allActiveTags : Collections.emptySet();
    }

    public String getProperty(String key) {
        return properties.get(key);
    }

    public String getProperty(String key, String def) {
        return properties.getOrDefault(key, def);
    }

    /** The table's line filter is on (the default): rows are filtered by, and carry, the source column. */
    public boolean lineFilter() {
        return Boolean.parseBoolean(getProperty(DictionaryTableMeta.HEADER_LINE_FILTER_KEY, "true"));
    }

    /** Name of the source column: the table's, the {@code GOR_TABLE_SOURCE_COLUMN} environment's or the default. */
    public String sourceColumn() {
        return configProperty(DictionaryTableMeta.HEADER_SOURCE_COLUMN_KEY, DictionaryTableMeta.DEFAULT_SOURCE_COLUMN);
    }

    /** The headers of the table's files are checked against each other. */
    public boolean validateFiles() {
        return Boolean.parseBoolean(configProperty(TableHeader.HEADER_VALIDATE_FILES_KEY,
                System.getProperty("GOR_TABLE_VALIDATE_FILES", "true")));
    }

    /**
     * None of the sources was selected by the requested tags: the sources are then at most the first active entry of
     * a .gord, there for its header.
     */
    public boolean nothingSelected(Collection<String> requestedTags) {
        if (requestedTags == null) {
            return false;
        }
        for (SelectedSource source : sources) {
            if (selectedBy(source, requestedTags)) {
                return false;
            }
        }
        return true;
    }

    /**
     * The selection of a .gord table file, as a provider answers for the same table: nothing selected gives the first
     * active entry (for the header), a bucket carries the tags of its deleted entries.
     */
    public static TableSelection ofGord(DictionaryTableReader<? extends DictionaryEntry> table, Set<String> tags,
                                        boolean allowBucketAccess, boolean silentTagFilter) {
        List<? extends DictionaryEntry> selected = table.getOptimizedLines(tags, allowBucketAccess, silentTagFilter);
        if (selected.isEmpty()) {
            for (DictionaryEntry e : table.getEntries()) {
                if (!e.isDeleted()) {
                    selected = List.of(e);
                    break;
                }
            }
        }
        List<SelectedSource> sources = new ArrayList<>(selected.size());
        for (DictionaryEntry e : selected) {
            // A bucket: rows of its deleted entries are still in it.
            Collection<String> deletedTags = e.isSourceInserted()
                    ? table.getBucketDeletedFiles(PathUtils.getFileName(e.getContent())) : null;
            if (e instanceof GorDictionaryEntry ge && ge.getRange() != null) {
                // As written: unset values stay null / -1, so a range without a stop is open-ended.
                GenomicRange r = ge.getRange();
                sources.add(new SelectedSource(e.getContentRelative(), e.getAlias(), e.getTags(), r.getStartChr(),
                        r.getStartPosAsSet(), r.getStopChrAsSet(), r.getStopPosAsSet(), e.isSourceInserted(), deletedTags));
            } else {
                sources.add(new SelectedSource(e.getContentRelative(), e.getAlias(), e.getTags(), null,
                        SelectedSource.NO_POS, null, SelectedSource.NO_POS, e.isSourceInserted(), deletedTags));
            }
        }
        Set<String> activeTags = table.getAllActiveTags();
        // The effective source column: a table without the property may name it in its header line.
        return new TableSelection(null, table.getContentRootPath(),
                properties(table, table.getProperty(DictionaryTableMeta.HEADER_SOURCE_COLUMN_KEY)), table.getColumns(),
                sources, table.hasDeletedEntries(), !activeTags.isEmpty(), activeTags);
    }

    /** The selection of a .nord table file: no buckets, and no sources when nothing is selected. */
    public static TableSelection ofNord(DictionaryTableReader<? extends DictionaryEntry> table, Set<String> tags,
                                        boolean silentTagFilter) {
        List<? extends DictionaryEntry> selected = table.getOptimizedLines(tags, false, silentTagFilter);
        List<SelectedSource> sources = new ArrayList<>(selected.size());
        for (DictionaryEntry e : selected) {
            sources.add(new SelectedSource(e.getContentRelative(), e.getAlias(), e.getTags(), null,
                    SelectedSource.NO_POS, null, SelectedSource.NO_POS, false, null));
        }
        // The source column as the .nord reader takes it: from the property only, not from the header line.
        String sourceColumn = table.containsProperty(DictionaryTableMeta.HEADER_SOURCE_COLUMN_KEY)
                ? table.getProperty(DictionaryTableMeta.HEADER_SOURCE_COLUMN_KEY) : null;
        return new TableSelection(null, table.getRootPath(), properties(table, sourceColumn), table.getColumns(), sources,
                table.hasDeletedEntries(), !table.getAllActiveTags().isEmpty(), Collections.emptySet());
    }

    /** The header properties the dictionary readers use. */
    private static Map<String, String> properties(DictionaryTableReader<?> table, String sourceColumn) {
        Map<String, String> properties = new HashMap<>();
        if (sourceColumn != null) {
            properties.put(DictionaryTableMeta.HEADER_SOURCE_COLUMN_KEY, sourceColumn);
        }
        for (String key : new String[]{DictionaryTableMeta.HEADER_LINE_FILTER_KEY, TableHeader.HEADER_COLUMNS_KEY,
                TableHeader.HEADER_VALIDATE_FILES_KEY}) {
            String value = table.getProperty(key);
            if (value != null) {
                properties.put(key, value);
            }
        }
        return properties;
    }

    // Same lookup order as the table classes (TableInfoBase.getConfigTableProperty): header, environment, default.
    private String configProperty(String key, String def) {
        String value = getProperty(key);
        if (value != null) {
            return value;
        }
        String env = System.getenv("GOR_TABLE_" + key);
        return env != null ? env : def;
    }

    private static boolean selectedBy(SelectedSource source, Collection<String> requested) {
        String[] tags = source.tags();
        if (tags.length > 0) {
            for (String tag : tags) {
                if (requested.contains(tag)) {
                    return true;
                }
            }
            return false;
        }
        return source.alias() != null && requested.contains(source.alias());
    }
}
