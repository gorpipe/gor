package org.gorpipe.gor.table.view;

import org.gorpipe.gor.table.TableHeader;
import org.gorpipe.gor.table.dictionary.DictionaryTableMeta;
import org.gorpipe.gor.table.provider.SelectedSource;

import java.util.List;
import java.util.Set;

/**
 * What the dictionary readers read of a table for one selection: its header and the selected sources.  Read-only.
 *
 * <p>Implemented over the table classes ({@link TableFileView}) and over a table provider's selection
 * ({@link ServedTableView}), so the readers have one code path for both.
 */
public interface TableView {

    /** Path of the table, as resolved. */
    String path();

    /** Root that relative source paths resolve against. */
    String rootPath();

    /** Header property, null if not set. */
    String getProperty(String key);

    /** Header property; if not set the {@code GOR_TABLE_<key>} environment variable, then {@code def}. */
    String configProperty(String key, String def);

    /** Column names of the table's sources, empty if the table does not list them. */
    String[] columns();

    /**
     * The selected sources: active entries and, where bucket access is allowed, buckets in place of their entries.
     * For a .gord where nothing is selected: the first active entry (read for its header), see
     * {@link #nothingSelected()}.
     */
    List<SelectedSource> sources();

    /** The selection matched nothing, so {@link #sources()} is at most the entry read for its header. */
    boolean nothingSelected();

    /** The table has deleted entries (their rows may still be in buckets). */
    boolean hasDeletedEntries();

    /** The table has active entries with tags or aliases. */
    boolean hasActiveTags();

    /** All active tags of the table.  Needed only if {@link #hasDeletedEntries()}. */
    Set<String> allActiveTags();

    /** The table file was loaded for this view (a provider's selection is served, not loaded). */
    boolean loadedFromFile();

    default boolean lineFilter() {
        String value = getProperty(DictionaryTableMeta.HEADER_LINE_FILTER_KEY);
        return value == null || Boolean.parseBoolean(value);
    }

    default String sourceColumn() {
        return configProperty(DictionaryTableMeta.HEADER_SOURCE_COLUMN_KEY, DictionaryTableMeta.DEFAULT_SOURCE_COLUMN);
    }

    default boolean validateFiles() {
        return Boolean.parseBoolean(configProperty(TableHeader.HEADER_VALIDATE_FILES_KEY,
                System.getProperty("GOR_TABLE_VALIDATE_FILES", "true")));
    }
}
