package org.gorpipe.gor.table.provider;

import java.util.Collection;
import java.util.Collections;

/**
 * One source selected from a dictionary table (a file entry or a bucket).
 *
 * @param content           content path as stored in the table (relative to {@link TableSelection#rootPath()}, or
 *                          absolute).
 * @param alias             alias of the entry (null for buckets).
 * @param tags              tags of the entry as written (column 7 on), empty if the entry has only an alias; for a
 *                          bucket, the tags and the aliases of the entries in it (the bucket's rows are filtered by
 *                          both, as in the file read).
 * @param startChr          range start chromosome, null if not set.
 * @param startPos          range start position, {@link #NO_POS} if not set.
 * @param stopChr           range stop chromosome, null if not set (the range is then open-ended).
 * @param stopPos           range stop position, {@link #NO_POS} if not set.
 * @param sourceInserted    true for a bucket (the source column is in the file).
 * @param bucketDeletedTags for a bucket: tags of deleted entries whose rows are still in it.
 */
public record SelectedSource(String content,
                             String alias,
                             String[] tags,
                             String startChr,
                             int startPos,
                             String stopChr,
                             int stopPos,
                             boolean sourceInserted,
                             Collection<String> bucketDeletedTags) {

    /** Unset range position (as the dictionary readers use it). */
    public static final int NO_POS = -1;

    public SelectedSource {
        tags = tags != null ? tags : new String[0];
        bucketDeletedTags = bucketDeletedTags != null ? bucketDeletedTags : Collections.emptyList();
    }
}
