package org.gorpipe.gor.driver.meta;

import java.util.Set;

/**
 * Options a dictionary table source (.gord, .nord) applies when reading its own entries.
 *
 * @param tags                  tags to select (-f / -ff), or null for all.
 * @param silentTagFilter       -fs: tags not in the table are ignored instead of an error.
 * @param noLineFilter          -nf: tags select entries only, rows are not filtered on the source column.
 * @param allowBucketAccess     false with -Y: read the entry files, never the buckets.
 * @param sourceColumnName      -s: name of the source column, or null to use the table's SOURCE_COLUMN.
 * @param chromosome            -p chromosome, or null for all.
 * @param begin                 -p start position.
 * @param end                   -p end position.
 * @param enforceRelativeToRoot -P: entries must be relative to, and inside, the project root.
 * @param indexFile             -idx index file for the entries, or null.
 * @param referenceFile         -ref reference file for the entries, or null.
 * @param readEntryHeaders      nor -h: read the first line of each entry as its header.
 * @param nestedDictionary      the dictionary is an entry of another dictionary.
 */
public record DictionaryOptions(Set<String> tags,
                         boolean silentTagFilter,
                         boolean noLineFilter,
                         boolean allowBucketAccess,
                         String sourceColumnName,
                         String chromosome,
                         int begin,
                         int end,
                         boolean enforceRelativeToRoot,
                         String indexFile,
                         String referenceFile,
                         boolean readEntryHeaders,
                         boolean nestedDictionary) {

    /** Options of a dictionary read on its own (not nested). */
    public DictionaryOptions(Set<String> tags, boolean silentTagFilter, boolean noLineFilter, boolean allowBucketAccess,
                             String sourceColumnName, String chromosome, int begin, int end,
                             boolean enforceRelativeToRoot, String indexFile, String referenceFile,
                             boolean readEntryHeaders) {
        this(tags, silentTagFilter, noLineFilter, allowBucketAccess, sourceColumnName, chromosome, begin, end,
                enforceRelativeToRoot, indexFile, referenceFile, readEntryHeaders, false);
    }

    /** No tags, no range: read the whole table. */
    public static final DictionaryOptions DEFAULT = new DictionaryOptions(null, false, false, true, null, null, 0, Integer.MAX_VALUE, false, null, null, false);

    /**
     * The options for a dictionary nested in another: the tags select from all the dictionaries, so tags one of them
     * does not have are not an error.
     */
    public DictionaryOptions nested() {
        return new DictionaryOptions(tags, true, noLineFilter, allowBucketAccess, sourceColumnName, chromosome, begin, end,
                enforceRelativeToRoot, indexFile, referenceFile, readEntryHeaders, true);
    }
}
