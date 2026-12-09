package org.gorpipe.gor.table.provider;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Result of a table selection: what a query needs from a dictionary table, without reading the table file.
 *
 * @param versionId         id of the table version the selection was made from.  Must change when the table changes
 *                          (query cache signatures use it).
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
}
