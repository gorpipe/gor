package org.gorpipe.gor.table.provider;

import org.gorpipe.gor.table.NorDictionaryTable;
import org.gorpipe.gor.table.TableHeader;
import org.gorpipe.gor.table.dictionary.DictionaryTableMeta;
import org.gorpipe.gor.table.dictionary.DictionaryTableReader;
import org.gorpipe.gor.table.dictionary.gor.GorDictionaryTable;
import org.gorpipe.gor.util.DataUtil;

import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Test-only provider that answers from GOR's table classes ({@link GorDictionaryTable} / {@link NorDictionaryTable}
 * and their access optimizer), as a table service would.  Running the query suites through it shows that a
 * provider's selection gives the same results as GOR's file read.
 *
 * <p>Unlike a real provider it reads the table file (it stands in for the service).
 */
public class TableClassesTableProvider implements TableReadProvider {

    // Header keys the dictionary readers use.
    private static final String[] KEYS = {
            DictionaryTableMeta.HEADER_SOURCE_COLUMN_KEY, DictionaryTableMeta.HEADER_LINE_FILTER_KEY,
            DictionaryTableMeta.HEADER_BUCKETIZE_KEY, DictionaryTableMeta.HEADER_UNIQUE_TAGS_KEY,
            TableHeader.HEADER_COLUMNS_KEY, TableHeader.HEADER_VALIDATE_FILES_KEY, TableHeader.HEADER_SERIAL_KEY};

    public final AtomicLong gordServed = new AtomicLong();
    public final AtomicLong nordServed = new AtomicLong();

    @Override
    public String getName() {
        return "test-table-classes";
    }

    @Override
    public Optional<TableSelection> select(TableSelectRequest request) {
        String lower = request.path().toLowerCase();
        if (!request.fileReader().exists(request.path())) {
            // An unknown table is not served (as a table service answers): GOR then reads, and reports, the file.
            return Optional.empty();
        }
        if (DataUtil.isGord(lower)) {
            return Optional.of(selectGord(request));
        } else if (DataUtil.isNord(lower)) {
            return Optional.of(selectNord(request));
        }
        return Optional.empty();
    }

    private TableSelection selectGord(TableSelectRequest request) {
        GorDictionaryTable table = new GorDictionaryTable(request.path(), request.fileReader());
        TableSelection selection = TableSelection.ofGord(table, request.tags(), request.allowBucketAccess(),
                request.silentTagFilter());
        gordServed.incrementAndGet();
        return served(table, selection);
    }

    private TableSelection selectNord(TableSelectRequest request) {
        NorDictionaryTable table = new NorDictionaryTable(request.path(), request.fileReader());
        TableSelection selection = TableSelection.ofNord(table, request.tags(), request.silentTagFilter());
        nordServed.incrementAndGet();
        return served(table, selection);
    }

    /** As a service answers: with the table's version, and its effective header properties. */
    private static TableSelection served(DictionaryTableReader<?> table, TableSelection selection) {
        Map<String, String> props = new HashMap<>();
        // Effective values, not raw header props: SOURCE_COLUMN falls back to the dictionary's header line.
        for (String key : KEYS) {
            String value = table.getProperty(key);
            if (value != null) props.put(key, value);
        }
        return new TableSelection(table.getId(), selection.rootPath(), props, selection.columns(), selection.sources(),
                selection.hasDeletedEntries(), selection.hasActiveTags(), selection.allActiveTags());
    }
}
