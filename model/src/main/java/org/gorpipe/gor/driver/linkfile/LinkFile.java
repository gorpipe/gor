package org.gorpipe.gor.driver.linkfile;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.google.common.util.concurrent.UncheckedExecutionException;

import org.gorpipe.base.config.PropsHelper;
import org.gorpipe.exceptions.GorResourceException;
import org.gorpipe.exceptions.GorSourceChangedException;
import org.gorpipe.gor.driver.meta.SourceReference;
import org.gorpipe.gor.driver.providers.stream.StreamUtils;
import org.gorpipe.gor.driver.providers.stream.sources.StreamSource;
import org.gorpipe.gor.model.DriverBackedFileReader;
import org.gorpipe.gor.model.FileReader;
import org.gorpipe.gor.session.GorSession;
import org.gorpipe.gor.table.util.PathUtils;
import org.gorpipe.gor.util.DataUtil;
import org.gorpipe.util.Strings;

import static org.gorpipe.gor.driver.linkfile.LinkFileMeta.HEADER_DATA_LIFECYCLE_MANAGED_KEY;

/**
 * Class to work with link files, read, write and access metadata.
 *
 * Link file format, a valid nor format.  Example:
 *
 * ## VERSION=<file format version>
 * ## SERIAl=<serial number of this link file>
 * ## ENTRIES_COUNT_MAX=<max entries to store in this file>
 * ## ENTRIES_AGE_MAX=<max age of entries>
 * # FILE\tTIMESTAMP\tMD5\tSERIAL\tINFO
 * source/var/var.gorz\t1734304890790\tABCDEAF13422\t1\tSome info
 * source/var/var.gorz\t1734305124533\t334DEAF13422\t2\tSome other info
 *
 * Notes:
 * 1. No timestamp or serial is treated as 0 (older).
 * 2. Entries are added to the bottom.
 * 3. If entries have the same timestamp, the appearing later in the file is picked.
 * 4. Required fields.
 *     - URL
 * 5, Optional fields.
 *     - TIMESTAMP - in ISO data format or milliseconds since epoch, active time.
 *     - MD5 - md5 checksum of the file or data the link points to.
 *     - SERIAL - incrementing serial number for the link file entry.
 *     - INFO - free text info field.
 * 6, Required meta fields.
 *     - VERSION - Link file format version.
 * 7. Optional meta fields.  See:  LinkFileMeta for complete list.
 *     - SERIAL - serial number of this link file.
 *     - ENTRIES_COUNT_MAX - max entries to store in this file.
 *     - ENTRIES_AGE_MAX - max age of entries in milliseconds.
 *     - REUSE_STRATEGY - what appending an entry whose MD5 matches an existing entry does (V1 only):
 *         REUSE (default, gor.link.versioned.reuse.strategy.default) - same MD5 as the latest entry: no new entry,
 *                the latest entry's serial is bumped (timestamp kept) and the file is saved, showing the update ran.
 *                The new INFO keys are merged into the entry's INFO, ORIGINAL_SERIAL records the entry's serial
 *                before its first identical update and IDENTICAL_UPDATES counts them (serials can have gaps).
 *                Same MD5 as an older entry: new entry pointing at the existing data.
 *         REUSE_SILENT - as REUSE, but same MD5 as the latest entry leaves the file untouched (not saved), unless
 *                the save has entries to garbage collect.
 *         REUSE_DATA - always a new entry, pointing at the existing data on a match.
 *         NO_REUSE - always a new entry with the new data.
 *     An entry's data is only reused when the link is lifecycle managed or the entry has the same URL: an unmanaged
 *     link can not tell whether another URL still holds that data.  MD5 is compared ignoring case.  URLs are compared
 *     resolved (a relative URL is relative to the link file).
 *     DATA_LIFECYCLE_MANAGED - GOR owns the data of every entry, whoever wrote it, and deletes it when no entry uses
 *     it: on garbage collection, and when an append reuses existing data (the data given is deleted at once, unless
 *     an entry points at it).  See getLastAppend().
 * 8. The latest entry is never garbage collected.
 * 9. Rolling back the latest entry first undoes its identical updates (restores its serial to ORIGINAL_SERIAL), the
 *    next rollback removes it.  Not possible after REUSE_SILENT (which leaves no trace).
 * 10. INFO (V1) is key=value;key2=value2.  Info without a key is read as INFO=info; INFO is written last and takes the
 *    rest of the field.  See LinkFileEntryInfo.
 * 11. Serials only grow.  The file SERIAL goes up on every save and is never below the latest entry's serial.  A new
 *    entry (or identical update) gets a serial above both, so a serial is never used twice, even after a rollback
 *    (entry serials can have gaps).
 *
 */
public abstract class LinkFile {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(LinkFile.class);

    // Approx max size of link file content to read or write. Stop adding lines if exceeded. Don't load if twice this size.
    public static final int LINK_FILE_MAX_SIZE = PropsHelper.getInt("gor.driver.link.maxfilesize", 100000);
    private static final boolean USE_LINK_CACHE = PropsHelper.getBoolean("gor.driver.link.cache", true);
    private static final boolean USE_LINK_CACHE_SESSION = PropsHelper.getBoolean("gor.driver.link.cache.session", true);

    public static final String LINK_FILE_VALIDATE_LOAD = "gor.driver.link.validate.load";
    public static final String LINK_FILE_VALIDATE_SAVE = "gor.driver.link.validate.save";

    private static final Cache<String, CachedLinkContent> staticLinkCache = Caffeine.newBuilder()
            .maximumSize(10000)
            .expireAfterWrite(5, TimeUnit.MINUTES).build();

    // A save cannot reach the link caches of other sessions, so it leaves a mark here instead and any
    // cached entry for the path whose read started before the mark is dropped on lookup.  Bounded and
    // expiring like the content caches, so a mark outlives every entry it has to retire.
    private static final Cache<String, Long> linkWriteMarks = Caffeine.newBuilder()
            .maximumSize(10000)
            .expireAfterWrite(5, TimeUnit.MINUTES).build();

    public static LinkFile load(StreamSource source) throws IOException {
        var content = loadContentFromSource(source);
        var meta = LinkFileMeta.createOrLoad(content, null, false);
        return create(source, meta, content).markPersisted();
    }

    public static LinkFile createOrLoad(StreamSource source, String version) throws IOException {
        var content = loadContentFromSource(source);
        var meta = LinkFileMeta.createOrLoad(content, version, false);
        return create(source, meta, content).markPersisted();
    }

    public static LinkFile create(StreamSource source, String content) {
        var meta = LinkFileMeta.createOrLoad(content, null, true);
        return create(source, meta, content);
    }

    public static LinkFile create(StreamSource source, LinkFileMeta meta, String content) {
        return switch (meta.getVersion()) {
            case "0" -> new LinkFileV0(source, meta, content);
            case "1" -> new LinkFileV1(source, meta, content);
            default -> throw new GorResourceException("Unsupported link file version: " + meta.getVersion(), source.getFullPath());
        };
    }

    public static LinkFile loadV0(StreamSource source) throws IOException {
        var content = loadContentFromSource(source);
        return new LinkFileV0(source, LinkFileMeta.createOrLoad(content, LinkFileV0.VERSION, true), content).markPersisted();
    }

    public static LinkFile loadV1(StreamSource source) throws IOException {
        var content = loadContentFromSource(source);
        return new LinkFileV1(source, LinkFileMeta.createOrLoad(content, LinkFileV1.VERSION, true), content).markPersisted();
    }

    public static LinkFile createV0(StreamSource source, String content) {
        return new LinkFileV0(source, LinkFileMeta.createOrLoad(content, LinkFileV0.VERSION, true), content);
    }

    public static LinkFile createV1(StreamSource source, String content) {
        return new LinkFileV1(source, LinkFileMeta.createOrLoad(content, LinkFileV1.VERSION, true), content);
    }

    public static String validateAndUpdateLinkFileName(String linkFilePath) {
        if (Strings.isNullOrEmpty(linkFilePath) || DataUtil.isLink(linkFilePath)) {
            return linkFilePath;
        } else {
            return DataUtil.toLink(linkFilePath);
        }
    }

    protected final StreamSource source;
    protected final LinkFileMeta meta;
    protected final List<LinkFileEntry> entries;  // Entries sorted by time (oldest first)

    // Header as last read from or written to the source (null if the content did not come from the source), whether
    // the entries changed since, and whether a REUSE_SILENT append was a no-op.  Together they let a save that would
    // write back the same content be skipped.
    private String persistedHeader;
    private boolean entriesChanged = true;
    protected boolean silentNoOp;
    protected AppendResult lastAppend = AppendResult.NEW_DATA;


    protected LinkFile(StreamSource source, LinkFileMeta meta, String content) {
        this.source = source;
        this.meta = meta;
        this.entries = parseEntries(content);

        if (PropsHelper.getBoolean(LINK_FILE_VALIDATE_LOAD, false)) {
            validate();
        }
    }

    public LinkFileMeta getMeta() {
        return meta;
    }

    public int getSerial() {
        return meta.getPropertyInt(LinkFileMeta.HEADER_SERIAL_KEY, 0);
    }

    /**
     * Serial for the next entry: above both the file serial and the latest entry.  The file serial goes up on every
     * save and never below the latest entry, so a serial is never used twice, even after a rollback removed the entry
     * that had it (a gap in the entry serials shows changes that left no entry).
     */
    public int getNextSerial() {
        var latest = getLatestEntry();
        return Math.max(getSerial(), latest != null ? latest.serial() : 0) + 1;
    }

    public String getPath() {
        return source.getFullPath();
    }

    public String getEntryUrl(long timestamp) {
        return getUrlFromEntry(getEntry(timestamp));
    }

    public String getLatestEntryUrl() {
        return getUrlFromEntry(getLatestEntry());
    }

    public String getUrlFromEntry(LinkFileEntry entry) {
        var linkUrl = getDataPath(entry);

        // Handle the link sub-path if needed.
        SourceReference sourceReference = source.getSourceReference();
        if (sourceReference != null) {
            String linkSubPath = sourceReference.getLinkSubPath();
            linkUrl = linkSubPath != null ? linkUrl + linkSubPath : linkUrl;
        }

        return linkUrl;
    }

    /**
     * Path of the entry's data: its URL, a relative URL resolved against the link file's folder.  Unlike
     * {@link #getUrlFromEntry} without the link sub-path of the source reference, so it names the data file itself.
     */
    protected String getDataPath(LinkFileEntry entry) {
        var linkUrl = entry != null ? entry.url() : null;
        if (linkUrl != null && !PathUtils.isAbsolutePath(linkUrl) && this.source != null) {
            // Allow relative links:
            linkUrl = PathUtils.resolve(PathUtils.getParent(this.source.getFullPath()), linkUrl);
        }
        return linkUrl;
    }

    /**
     * True if the entries point at the same data (see {@link #getDataPath}).
     */
    protected boolean isSameUrl(LinkFileEntry a, LinkFileEntry b) {
        return getDataPath(a).equals(getDataPath(b));
    }

    /**
     * What the last {@link #appendEntry} did with the data it was given.
     *
     * @param dataReused  the data has the same MD5 as an existing entry, whose data the link uses (see REUSE_STRATEGY).
     * @param reusedUrl   path of the existing data the link uses, when not the data given; otherwise null.
     * @param deletedUrl  path of the data given, deleted because the link is DATA_LIFECYCLE_MANAGED and uses the
     *                    existing data; otherwise null (also when there was no file to delete).
     * Both are resolved like {@link #getDataPath}.
     */
    public record AppendResult(boolean dataReused, String reusedUrl, String deletedUrl) {
        public static final AppendResult NEW_DATA = new AppendResult(false, null, null);
    }

    public AppendResult getLastAppend() {
        return lastAppend;
    }

    protected String getHeader() {
        return meta.formatHeader();
    }

    /**
     * Mark the content as what the source holds (just loaded from or saved to it).
     */
    protected LinkFile markPersisted() {
        persistedHeader = getHeader();
        entriesChanged = false;
        silentNoOp = false;
        return this;
    }

    protected void markEntriesChanged() {
        entriesChanged = true;
    }

    /**
     * True when saving would write back what the source already holds: a REUSE_SILENT append was a no-op, no entry
     * changed and the header is as read (or last written).
     */
    private boolean isUnchanged() {
        return silentNoOp && !entriesChanged && persistedHeader != null && getHeader().equals(persistedHeader)
                && source.exists();
    }

    public List<LinkFileEntry> getEntries() {
        return entries;
    }

    public int getEntriesCount() {
        return entries.size();
    }

    /**
     * Get the entry that matches the timestamp.
     * @param timestamp  timestamp to match
     * @return best match entry or null if no entries.
     */
    public LinkFileEntry getEntry(long timestamp) {
        int index = entries.size() - 1;
        while (index >= 0 && entries.get(index).timestamp() > timestamp) {
            index--;
        }
        if (index < 0) {
            log.warn("No entry found for timestamp: %d in link file: %s".formatted(timestamp, source.getFullPath()));
            for (var entry : entries) {
                log.warn(" Entry: " + entry.url() + " ts: " + entry.timestamp());
            }
        }
        return index >= 0 ? entries.get(index) : null;
    }

    /**
     * Get the latest entry.
     * @return the latest entry
     */
    public LinkFileEntry getLatestEntry() {
        return entries != null && !entries.isEmpty() ? entries.get(entries.size() - 1) : null;
    }

    public void setEntriesCountMax(int entriesCountMax) {
        meta.setEntriesCountMax(entriesCountMax);
    }

    public int getEntriesCountMax() {
        return meta.getEntriesCountMax();
    }

    public void setEntriesAgeMax(int entriesAgeMax) {
        meta.setEntriesAgeMax(entriesAgeMax);
    }

    public long getEntriesAgeMax() {
        return meta.getEntriesAgeMax();
    }

    public void setEntriesCountMin(int entriesCountMin) {
        meta.setEntriesCountMin(entriesCountMin);
    }

    public int getEntriesCountMin() {
        return meta.getEntriesCountMin();
    }

    public void setEntriesAgeMin(long entriesAgeMin) {
        meta.setEntriesAgeMin(entriesAgeMin);
    }

    public long getEntriesAgeMin() {
        return meta.getEntriesAgeMin();
    }

    public LinkFile appendEntry(String link, String md5) {
        return appendEntry(link, md5, null, null);
    }

    public LinkFile appendEntry(String link, String md5, String info) {
        return appendEntry(link, md5, info, new DriverBackedFileReader(null, "."));
    }

    public LinkFile appendEntry(String link, String md5, String info, FileReader reader) {
        return appendEntry(link, md5, info, 0, reader);
    }

    /**
     * Append an entry.
     *
     * @param minSerial the lowest serial the new entry may get (a table gives its own serial, so the table and the
     *                  link agree).  The entry gets a higher serial if the link has used it already.
     */
    public abstract LinkFile appendEntry(String link, String md5, String info, int minSerial, FileReader reader);

    public LinkFile appendMeta(String meta) {
        if (!Strings.isNullOrEmpty(meta)) {
            this.meta.loadAndMergeMeta(meta);
        }
        return this;
    }

    /**
     * Roll back the latest entry, if any: undo its identical updates, or remove it.  See {@link #rollbackLatest()}.
     *
     * @return true if identical updates were undone or an entry was removed, otherwise false.
     */
    public boolean rollbackLatestEntry() {
        return !RollbackResult.NOTHING.equals(rollbackLatest());
    }

    /**
     * What a rollback of the latest entry did.
     */
    public record RollbackResult(boolean entryRemoved, int identicalUpdatesUndone) {
        public static final RollbackResult NOTHING = new RollbackResult(false, 0);
    }

    /**
     * Roll back the latest entry: undo its identical updates if it has any (the data served is unchanged), otherwise
     * remove it.
     */
    public RollbackResult rollbackLatest() {
        if (entries.isEmpty()) {
            return RollbackResult.NOTHING;
        }
        markEntriesChanged();
        int undone = undoIdenticalUpdates();
        if (undone > 0) {
            return new RollbackResult(false, undone);
        }
        entries.remove(entries.size() - 1);
        return new RollbackResult(true, 0);
    }

    /**
     * Undo the identical updates recorded on the latest entry (REUSE), if any.
     *
     * @return the number of identical updates undone.
     */
    protected int undoIdenticalUpdates() {
        return 0;
    }

    /**
     * Remove entries that are newer than the provided timestamp.
     *
     * @param timestamp the timestamp to roll back to (inclusive)
     * @return true if one or more entries were removed, otherwise false.
     */
    public boolean rollbackToTimestamp(long timestamp) {
        boolean removed = false;
        while (!entries.isEmpty() && entries.get(entries.size() - 1).timestamp() > timestamp) {
            entries.remove(entries.size() - 1);
            removed = true;
            markEntriesChanged();
        }
        return removed;
    }

    public void save(FileReader reader) {
        save(-1, reader);
    }

    public void save(long timestamp, FileReader reader) {
        if (isUnchanged() && countEntriesToKeep(timestamp, new StringBuilder(getHeader())) == entries.size()) {
            log.debug("Link file {} unchanged, not saved", source.getFullPath());
            return;
        }
        try (OutputStream os = source.getOutputStream()) {
            save(os, timestamp, reader);
        } catch (IOException e) {
            throw new GorResourceException("Could not save: " + source.getFullPath(), source.getFullPath(), e);
        } finally {
            // Whatever we cached for this link file is now wrong.  The cache tolerates a link rewritten
            // by another process going unnoticed until it expires, but never one rewritten here.
            //
            // After the stream is closed, not before: closing is what renames the temp file into place
            // for an atomic write, so a resolution running in between would otherwise read the old
            // content and re-cache it behind us.  In a finally so a failed write drops it too.
            invalidateCachedContent(source);
        }
        // Only after the stream closed: close commits an atomic (or object store) write.
        markPersisted();
    }


    private void save(OutputStream os, long timestamp, FileReader reader) {
        if (PropsHelper.getBoolean(LINK_FILE_VALIDATE_SAVE, false)) {
            validate();
        }

        // Every save raises the file serial, and it never falls below the latest entry (see getNextSerial).
        var latest = getLatestEntry();
        meta.setProperty(LinkFileMeta.HEADER_SERIAL_KEY, Integer.toString(
                Math.max(Integer.parseInt(meta.getProperty(LinkFileMeta.HEADER_SERIAL_KEY, "0")) + 1,
                        latest != null ? latest.serial() : 0)));

        var content = new StringBuilder(getHeader());
        int kept = countEntriesToKeep(timestamp, content);
        if (kept < entries.size()) {
            checkAndGCEntries(0, entries.size() - 1 - kept, reader);
        }

        try {
            os.write(content.toString().getBytes());
        } catch (IOException e) {
            throw new GorResourceException("Could not save: " + source.getFullPath(), source.getFullPath(), e);
        }
    }

    /**
     * Add the entries to keep, newest first until the retention limits are reached, to the content (which holds the
     * header).
     *
     * @return the number of (newest) entries kept.
     */
    private int countEntriesToKeep(long timestamp, StringBuilder content) {
        var currentTimestamp = timestamp > 0 ? timestamp : System.currentTimeMillis();
        int headerLength = content.length();
        for (var i = 0; i < entries.size(); i++) {
            var entry = entries.get(entries.size() - 1 - i);
            if (isMaxEntriesReached(i, entry, currentTimestamp, content)) {
                return i;
            }
            content.insert(headerLength, entry.format() + "\n");
        }
        return entries.size();
    }

    private boolean isMaxEntriesReached(int entriesAdded, LinkFileEntry entry, long currentTimestamp, StringBuilder content) {
        if (entriesAdded == 0) {
            // Always keep the latest entry.  A reused entry keeps its original timestamp, so it can be old.
            return false;
        }
        boolean tooManyEntries = entriesAdded >= getEntriesCountMax();
        boolean entryTooOld = entry.timestamp() > 0 && currentTimestamp - entry.timestamp() > getEntriesAgeMax();
        boolean fileTooLarge = content.length() > LINK_FILE_MAX_SIZE;
        boolean protectedByMinCount = entriesAdded < getEntriesCountMin();
        boolean protectedByMinAge = getEntriesAgeMin() > 0 && entry.timestamp() > 0
                && currentTimestamp - entry.timestamp() < getEntriesAgeMin();

        // Min count and age take precedence over max count and age, but if the file is too large we need to stop regardless.

        boolean maxEntriesReached = fileTooLarge || ((tooManyEntries || entryTooOld) && !protectedByMinCount && !protectedByMinAge);
        return maxEntriesReached;
    }

    protected abstract List<LinkFileEntry> parseEntries(String content);

    /**
     * Check internal consistency of this link file.
     *
     * @return list of human-readable violation strings; empty means the file is clean
     */
    public abstract List<String> checkIntegrity();

    /**
     * Validate the link file content.
     */
    public void validate() {
        var vialations = checkIntegrity();
        if (!vialations.isEmpty()) {
            throw new GorResourceException("Link file integrity check failed with %d violation(s):\n%s".formatted(vialations.size(), String.join("\n", vialations)),
                    source.getFullPath());
        }
    }

    // Check if we can garbage collect entries between fromIndex and toIndex (inclusive).

    /**
     * Check if we can garbage collect entries between fromIndex and toIndex (inclusive), if so do it.
     * @param fromIndex     fromIndex (inclusive)
     * @param toIndex       toIndex (inclusive)
     */
    protected void checkAndGCEntries(int fromIndex, int toIndex, FileReader reader) {
        if (meta.getPropertyBool(HEADER_DATA_LIFECYCLE_MANAGED_KEY, false)) {
            List<String> dataUrlsToDelete = new ArrayList<>();
            // Have managed link file.
            for (int i = fromIndex; i <= toIndex; i++) {
                var entry = entries.get(i);
                if (!matchEntryUrls(entry, toIndex + 1, entries.size() - 1)) {
                     // This entry url is not used by newer entries, can be deleted.
                     dataUrlsToDelete.add(getDataPath(entry));
                }
            }

            new Thread(() -> gcEntries(dataUrlsToDelete, reader)).start();

        }
    }

    private boolean matchEntryUrls(LinkFileEntry entry, int fromIndex, int toIndex) {
        for (int i = fromIndex; i <= toIndex; i++) {
            if (isSameUrl(entries.get(i), entry)) {
                return true;
            }
        }
        return false;
    }

    private void gcEntries(List<String> dataUrlsToDelete, FileReader reader) {
        var sourceLinkFielUrl = source.getFullPath();
        for (String linkUrl : dataUrlsToDelete) {
            var linkSource = reader.resolveUrl(linkUrl);
            if (linkSource != null && linkSource.exists()) {
                log.info("Garbage collecting link file {}, entry data for {}", sourceLinkFielUrl, linkUrl);
                try {
                    linkSource.delete();
                } catch (Exception e) {
                    log.warn("Failed to garbage collect link file {} entry data for {}", sourceLinkFielUrl, linkUrl, e);
                }
            }
        }
    }

    /**
     * Load content from the source if it exists.
     *
     * @param source the source to load from
     * @return the content of the link file or null if it does not exist (empty indicates version 0 link file).
     */
    public static String loadContentFromSource(StreamSource source) throws IOException {
        if (source == null || !source.exists()) {
            return null;
        }

        var path = source.getFullPath();
        var linkCache = USE_LINK_CACHE ? linkCache(source) : null;

        if (linkCache != null) {
            var cached = linkCache.getIfPresent(path);
            if (cached != null) {
                if (isRetiredByWrite(path, cached)) {
                    linkCache.invalidate(path);
                } else {
                    LinkFileCacheStats.recordCacheHit(path);
                    return cached.content();
                }
            }
        }

        var readStartedNanos = System.nanoTime();
        var content = readLimitedLinkContent(source);
        LinkFileCacheStats.recordRead(path, content);

        if (linkCache != null && isSimpleLinkFile(content)) {
            linkCache.put(path, new CachedLinkContent(content, readStartedNanos));
        }

        return content;
    }

    /** True if a save of this link file completed after the read behind this entry began. */
    private static boolean isRetiredByWrite(String path, CachedLinkContent cached) {
        var writtenAtNanos = linkWriteMarks.getIfPresent(path);
        return writtenAtNanos != null && cached.readStartedNanos() - writtenAtNanos <= 0;
    }

    /**
     * Retires every cached copy of this link file's content, in this session and in any other.
     *
     * <p>Dropping the entries we can reach is not enough on its own: the session caches belong to
     * whichever session was bound to the reading thread, and a resolution already in flight can put its
     * pre-write content into one of them after this call.  The mark covers both -- it outlives the
     * entries it retires, and it is checked on every lookup, so no cache has to be reachable from here.
     *
     * <p>Also for readers that must see a rewrite by another process, which the cache would otherwise
     * serve stale until it expires (e.g. a table writer under its lock, ENGKNOW-4431).
     */
    public static void invalidateCachedContent(StreamSource source) {
        var path = source.getFullPath();
        linkWriteMarks.put(path, System.nanoTime());
        staticLinkCache.invalidate(path);
        var session = GorSession.currentSession.get();
        if (session != null) {
            session.getCache().getLinkCache().invalidate(path);
        }
    }

    private static Cache<String, CachedLinkContent> linkCache(StreamSource source) {
        if (GorSession.currentSession.get() != null && USE_LINK_CACHE_SESSION) {
            return GorSession.currentSession.get().getCache().getLinkCache();
        }
        log.warn("No session available, can not use session link cache for " + source);
        return staticLinkCache;
    }

    /**
     * Only simple link files are cached.
     *
     * <p>A simple link file is a bare data path, rewritten so rarely that serving one up to the cache
     * expiry stale is an accepted trade -- and they are the common case, so this is where the saving is.
     *
     * <p>A versioned link file is rewritten in normal operation, by {@code appendEntry} and by
     * versioned-link GC.  A stale entry for one could resolve to a generation that GC has already
     * deleted, and it would do so silently.  Keying on the object length and last modified instead does
     * not help: that metadata is itself served from a cache with its own expiry, so the key would be
     * built from stale values and would match.  See ENGKNOW-3770.
     */
    private static boolean isSimpleLinkFile(String content) {
        return !Strings.isNullOrEmpty(content)
                && LinkFileV0.VERSION.equals(LinkFileMeta.createOrLoad(content, null, false).getVersion());
    }

    private static String readLimitedLinkContent(StreamSource source) {
        try {
            return readLimitedLinkContentOnce(source);
        } catch (GorSourceChangedException e) {
            // Link files are rewritten by appendEntry and GC; replaced while we read it (ENGKNOW-4312), read it again.
            log.info("Link file {} changed during read, reading it again", source.getFullPath());
            return readLimitedLinkContentOnce(source);
        }
    }

    private static String readLimitedLinkContentOnce(StreamSource source) {
        try (InputStream is = source.open()) {
            var content =  StreamUtils.readString(is, 2 * LINK_FILE_MAX_SIZE);
            if (content.length() > 2 * LINK_FILE_MAX_SIZE) {
                throw new GorResourceException(String.format("Link file '%s' too large (> %d bytes).",
                        source.getFullPath(), LINK_FILE_MAX_SIZE), source.getFullPath());
            }
            return content;
        } catch (IOException e) {
            throw new GorResourceException("Failed to read link file: " + source.getFullPath(), source.getFullPath(), e);
        } finally {
            // Release the handle this method acquired.  Sources reopen lazily (FileSource.open goes
            // through ensureOpenForRead, S3Source.close is a no-op), so this is transparent to anything
            // that uses the source afterwards -- LinkFile.save reopens it for writing.  While the cache
            // was keyed on the source object it pinned every source it was handed, which hid the fact
            // that callers do not close them; keyed on the path, they become collectable and an unclosed
            // read handle would survive only until the garbage collector ran the finalizer.
            try {
                source.close();
            } catch (Exception e) {
                log.debug("Failed to close link file source {} after reading", source.getFullPath(), e);
            }
        }
    }


}
