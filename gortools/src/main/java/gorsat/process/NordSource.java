package gorsat.process;

import org.gorpipe.gor.model.FileReader;
import org.gorpipe.gor.table.NorDictionaryTable;
import org.gorpipe.gor.table.TableHeader;
import org.gorpipe.gor.table.dictionary.DictionaryTableMeta;
import org.gorpipe.gor.table.dictionary.gor.GorDictionaryTableMeta;
import org.gorpipe.gor.table.provider.TableProviders;
import org.gorpipe.gor.table.provider.TableSelection;
import org.gorpipe.gor.table.util.PathUtils;
import org.slf4j.LoggerFactory;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * What {@link NordIterator} needs from a nor dictionary: either read from the .nord file
 * ({@link NorDictionaryTable}) or from a table provider selection (ENGKNOW-4385).
 */
public interface NordSource {

    /**
     * One selected nord entry.
     *
     * @param contentReal content path resolved against the table root.
     * @param alias       entry alias (source column value).
     */
    record Entry(String contentReal, String alias) {}

    String getPath();

    String getSourceColumn();

    String[] getColumns();

    boolean getLineFilter();

    boolean isValidateFiles();

    /**
     * @param filterEntries tags to select, or null for all.
     * @param ignoreMissing ignore tags not in the dictionary (-fs).
     */
    List<Entry> select(String[] filterEntries, boolean ignoreMissing);

    /** The entries were loaded from the .nord file (not served by a table provider). */
    boolean loadedFromFile();

    /**
     * A table provider's selection if one serves the table, the table file otherwise.  A selection with no entries
     * and no columns has no header to give (the file read takes it from the first entry file): the file is read.
     *
     * @param requestId the query's request id (per-query provider cache), or null.
     */
    static NordSource open(String path, FileReader fileReader, String[] filterEntries, boolean ignoreMissing, String requestId) {
        Optional<TableSelection> selection = providerSelection(path, fileReader, filterEntries, ignoreMissing, requestId);
        if (selection.isPresent()) {
            if (!selection.get().sources().isEmpty() || selection.get().columns().length > 0) {
                // The resolved path, like the table's path in the file read: nested-nord recursion checks compare them.
                return new FromSelection(fileReader.resolveUrl(path).getFullPath(), selection.get());
            }
            LoggerFactory.getLogger(NordSource.class).warn(
                    "Table provider selection for {} has no entries and no columns, reading the table file instead", path);
        }
        return new FromTable(new NorDictionaryTable(path, fileReader));
    }

    /**
     * A table provider serves the table (a table without a file may be served).  Asked as {@link #open} asks, so the
     * read reuses the answer.
     */
    static boolean isServedByProvider(String path, FileReader fileReader, String[] filterEntries, boolean ignoreMissing,
                                      String requestId) {
        return TableProviders.isActive(path)
                && providerSelection(path, fileReader, filterEntries, ignoreMissing, requestId).isPresent();
    }

    private static Optional<TableSelection> providerSelection(String path, FileReader fileReader, String[] filterEntries,
                                                              boolean ignoreMissing, String requestId) {
        return TableProviders.select(path, fileReader,
                filterEntries != null ? new HashSet<>(Arrays.asList(filterEntries)) : null, false, ignoreMissing, requestId);
    }

    static NordSource of(NorDictionaryTable table) {
        return new FromTable(table);
    }

    /**
     * Reads the .nord file (behaviour before ENGKNOW-4385).
     */
    final class FromTable implements NordSource {
        private final NorDictionaryTable table;

        FromTable(NorDictionaryTable table) {
            this.table = table;
        }

        @Override public String getPath() { return table.getPath(); }
        @Override public String getSourceColumn() { return table.getSourceColumn(); }
        @Override public String[] getColumns() { return table.getColumns(); }
        @Override public boolean getLineFilter() { return table.getLineFilter(); }
        @Override public boolean isValidateFiles() { return table.isValidateFiles(); }
        @Override public boolean loadedFromFile() { return table.isLoaded(); }

        @Override
        public List<Entry> select(String[] filterEntries, boolean ignoreMissing) {
            return table.getOptimizedLines(filterEntries != null ? new HashSet<>(Arrays.asList(filterEntries)) : null,
                            false, ignoreMissing).stream()
                    .map(e -> new Entry(e.getContentReal(table.getRootPath()), e.getAlias()))
                    .collect(Collectors.toList());
        }
    }

    /**
     * From a table provider selection; the selection was made with the same filter, so {@link #select} just returns it.
     */
    final class FromSelection implements NordSource {
        private final String path;
        private final TableSelection selection;

        FromSelection(String path, TableSelection selection) {
            this.path = path;
            this.selection = selection;
        }

        @Override public String getPath() { return path; }

        @Override
        public String getSourceColumn() {
            return configTableProperty(DictionaryTableMeta.HEADER_SOURCE_COLUMN_KEY, GorDictionaryTableMeta.DEFAULT_SOURCE_COLUMN);
        }

        @Override public String[] getColumns() { return selection.columns(); }
        @Override public boolean loadedFromFile() { return false; }

        @Override
        public boolean getLineFilter() {
            return Boolean.parseBoolean(selection.getProperty(DictionaryTableMeta.HEADER_LINE_FILTER_KEY, "true"));
        }

        @Override
        public boolean isValidateFiles() {
            return Boolean.parseBoolean(configTableProperty(TableHeader.HEADER_VALIDATE_FILES_KEY,
                    System.getProperty("GOR_TABLE_VALIDATE_FILES", "true")));
        }

        @Override
        public List<Entry> select(String[] filterEntries, boolean ignoreMissing) {
            return selection.sources().stream()
                    .map(s -> new Entry(PathUtils.resolve(selection.rootPath(), s.content()), s.alias()))
                    .collect(Collectors.toList());
        }

        // Same lookup order as TableInfoBase.getConfigTableProperty: table header, GOR_TABLE_<key> env, default.
        private String configTableProperty(String key, String def) {
            String value = selection.getProperty(key);
            if (value != null) return value;
            String env = System.getenv("GOR_TABLE_" + key);
            return env != null ? env : def;
        }
    }
}
