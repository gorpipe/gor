package org.gorpipe.gor.table.provider;

import org.gorpipe.gor.model.FileReader;

import java.util.Set;

/**
 * Request to select entries from a dictionary table.
 *
 * @param path              table path as given to the query (may be relative to the project, may be a table folder
 *                          or a link).
 * @param resolvedPath      the table path resolved by the query's file reader (after its access checks).
 * @param fileReader        the query's file reader (project root, security context).  Providers must not use it to
 *                          read the table file.
 * @param tags              tags/aliases to select (-f/-ff), or null for all entries.
 * @param allowBucketAccess may the selection use buckets (false with -Y, and always for .nord).
 * @param silentTagFilter   ignore tags that are not in the table (-fs) instead of failing.
 * @param timeoutMs         deadline for the provider call.
 */
public record TableSelectRequest(String path,
                                 String resolvedPath,
                                 FileReader fileReader,
                                 Set<String> tags,
                                 boolean allowBucketAccess,
                                 boolean silentTagFilter,
                                 long timeoutMs) {

    public boolean hasTags() {
        return tags != null && !tags.isEmpty();
    }
}
