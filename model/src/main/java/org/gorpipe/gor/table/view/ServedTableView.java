package org.gorpipe.gor.table.view;

import org.gorpipe.gor.table.provider.SelectedSource;
import org.gorpipe.gor.table.provider.TableSelection;

import java.util.Collection;
import java.util.List;
import java.util.Set;

/**
 * A table provider's selection as a {@link TableView}.
 */
public final class ServedTableView implements TableView {

    private final String path;
    private final TableSelection selection;
    private final Set<String> requestedTags;

    /**
     * @param path          path of the table.
     * @param selection     the provider's selection.
     * @param requestedTags the tags the selection was asked for, null for all.
     */
    public ServedTableView(String path, TableSelection selection, Set<String> requestedTags) {
        this.path = path;
        this.selection = selection;
        this.requestedTags = requestedTags;
    }

    @Override
    public String path() {
        return path;
    }

    @Override
    public String rootPath() {
        return selection.rootPath();
    }

    @Override
    public String getProperty(String key) {
        return selection.getProperty(key);
    }

    @Override
    public String configProperty(String key, String def) {
        String value = selection.getProperty(key);
        if (value != null) {
            return value;
        }
        String env = System.getenv("GOR_TABLE_" + key);
        return env != null ? env : def;
    }

    @Override
    public String[] columns() {
        return selection.columns();
    }

    @Override
    public List<SelectedSource> sources() {
        return selection.sources();
    }

    /**
     * A provider returns the first active entry when nothing is selected (see
     * {@link org.gorpipe.gor.table.provider.TableReadProvider}): nothing was selected if no source carries a
     * requested tag.
     */
    @Override
    public boolean nothingSelected() {
        return requestedTags != null && selection.sources().stream().noneMatch(source -> selectedBy(source, requestedTags));
    }

    @Override
    public boolean hasDeletedEntries() {
        return selection.hasDeletedEntries();
    }

    @Override
    public boolean hasActiveTags() {
        return selection.hasActiveTags();
    }

    @Override
    public Set<String> allActiveTags() {
        return selection.allActiveTags();
    }

    @Override
    public boolean loadedFromFile() {
        return false;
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
}
