package gorsat.process;

import org.gorpipe.gor.model.FileReader;
import org.gorpipe.gor.table.NorDictionaryTable;
import org.gorpipe.gor.table.provider.TableProviders;
import org.gorpipe.gor.table.provider.TableSelection;
import org.gorpipe.gor.table.view.ServedTableView;
import org.gorpipe.gor.table.view.TableFileView;
import org.gorpipe.gor.table.view.TableView;
import org.slf4j.LoggerFactory;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;

/**
 * Opens the {@link TableView} a {@link NordIterator} reads: a table provider's selection if one serves the table,
 * the .nord file otherwise.
 */
public final class NordSource {

    private NordSource() {}

    public static TableView open(String path, FileReader fileReader, String[] filterEntries, boolean ignoreMissing, String requestId) {
        Optional<TableSelection> selection = providerSelection(path, fileReader, filterEntries, ignoreMissing, requestId);
        if (selection.isPresent()) {
            if (!selection.get().sources().isEmpty() || selection.get().columns().length > 0) {
                return new ServedTableView(fileReader.resolveUrl(path).getFullPath(), selection.get(), tagSet(filterEntries));
            }
            LoggerFactory.getLogger(NordSource.class).warn(
                    "Table provider selection for {} has no entries and no columns, reading the table file instead", path);
        }
        return of(new NorDictionaryTable(path, fileReader), filterEntries, ignoreMissing);
    }

    /**
     * A table provider serves the table.  Asked as the read asks, so in a query the read reuses the answer.
     */
    public static boolean isServedByProvider(String path, FileReader fileReader, String[] filterEntries, boolean ignoreMissing,
                                             String requestId) {
        return TableProviders.isActive(path)
                && providerSelection(path, fileReader, filterEntries, ignoreMissing, requestId).isPresent();
    }

    /** The view of a table read with the table classes. */
    public static TableView of(NorDictionaryTable table, String[] filterEntries, boolean ignoreMissing) {
        return TableFileView.nord(table, tagSet(filterEntries), ignoreMissing);
    }

    private static Optional<TableSelection> providerSelection(String path, FileReader fileReader, String[] filterEntries,
                                                              boolean ignoreMissing, String requestId) {
        return TableProviders.select(path, fileReader, tagSet(filterEntries), false, ignoreMissing, requestId);
    }

    private static Set<String> tagSet(String[] filterEntries) {
        return filterEntries != null ? new HashSet<>(Arrays.asList(filterEntries)) : null;
    }
}
