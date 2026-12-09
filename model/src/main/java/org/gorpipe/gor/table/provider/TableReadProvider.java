package org.gorpipe.gor.table.provider;

import java.util.Optional;

/**
 * Read-only source of dictionary table content (.gord / .nord), used by the dictionary readers (GordReader,
 * NordIterator) before they read the table file.
 *
 * <p>GOR has no built-in providers: reading the table file is the default and the fallback.  Providers are add-ons,
 * registered with {@link java.util.ServiceLoader} (or {@link TableProviders#register}, mainly for tests).
 *
 * <p>Contract:
 * <ul>
 *     <li>Return {@link Optional#empty()} when the table is not served (unknown table, not configured, ...).  GOR then
 *     reads the file.</li>
 *     <li>A {@link org.gorpipe.exceptions.GorUserException} (bad tag, missing table, access denied, ...) is the
 *     query's error: GOR raises it without reading the file.  Any other exception (service down, timeout, bug) is
 *     logged and counted, and GOR reads the file, so a provider failure never fails a query by itself.  Report
 *     service failures with non-user exceptions.</li>
 *     <li>Return within {@link TableSelectRequest#timeoutMs()}.  GOR calls the provider on the query's thread without
 *     another thread around it (see ENGKNOW-4267): the provider owns the deadline.</li>
 *     <li>Do not open the table file: the point is a consistent table version without racing the writers that
 *     replace the file.</li>
 *     <li>Return what GOR's file read returns for the same table version, tags and bucket access (see
 *     {@link TableSelection} and {@link SelectedSource}).  When nothing is selected (silent tag filter), return for
 *     a .gord the table's first active entry, like the file read (its header is the query's header; the line
 *     filter decides which of its rows are kept, none when it is off), and for a .nord no sources and the table's
 *     columns (nor does not filter rows by tag).</li>
 *     <li>The path in the request has passed the query's access checks; serve only that table.</li>
 *     <li>Serve the table the table file holds (gor-table rewrites the file on each commit): not all readers ask
 *     providers.  {@code partgor -dict} builds its partitions from the table file and {@code nor -asdict} lists it;
 *     only the queries partgor generates read through providers.  While the file and the provider disagree, partgor's
 *     partitions do not match what its queries read.</li>
 * </ul>
 */
public interface TableReadProvider {

    /**
     * @return short name, used in logs and counters.
     */
    String getName();

    /**
     * Providers are tried in increasing priority order; the first one that serves the table wins.
     */
    default int getPriority() {
        return 0;
    }

    /**
     * @return false to skip this provider (e.g. not configured in this process).
     */
    default boolean isEnabled() {
        return true;
    }

    /**
     * Select table entries.
     *
     * @param request the table and the selection.
     * @return the selection, or empty if the table is not served by this provider.
     * @throws Exception a {@link org.gorpipe.exceptions.GorUserException} for the query's own errors, anything else on
     *                   failure (GOR then reads the file).
     */
    Optional<TableSelection> select(TableSelectRequest request) throws Exception;

    /**
     * The version of the table the provider serves, for query cache signatures.  Must change when the table changes.
     * Override it: GOR asks for it (uncached) for each query signature of a table with many or no tags, and the
     * default makes a full selection.
     *
     * @return the version id, or empty if the table is not served by this provider.
     */
    default Optional<String> versionId(TableSelectRequest request) throws Exception {
        return select(request).map(TableSelection::versionId);
    }
}
