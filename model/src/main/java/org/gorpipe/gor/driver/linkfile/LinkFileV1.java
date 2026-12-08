package org.gorpipe.gor.driver.linkfile;

import org.gorpipe.exceptions.GorResourceException;
import org.gorpipe.gor.driver.providers.stream.sources.StreamSource;
import org.gorpipe.gor.model.FileReader;
import org.gorpipe.util.Strings;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.gorpipe.gor.driver.linkfile.LinkFileMeta.HEADER_DATA_LIFECYCLE_MANAGED_KEY;

/**
 * Link file format, version 1.
 */
public class LinkFileV1 extends LinkFile {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(LinkFileV1.class);

    public static final String VERSION = "1";
    public static final String DEFAULT_TABLE_HEADER = "#File\tTimestamp\tMD5\tSerial\tInfo";

    enum LinkReuseStrategy {
        REUSE,            // Same MD5 as latest: bump the latest entry's serial.  Older match: new entry, reuse data.
        REUSE_SILENT,     // As REUSE, but same MD5 as latest leaves the link file untouched.
        REUSE_DATA,       // Reuse the data, create new entry.
        NO_REUSE          // No reuse, create new entry and data.
        // Managed links reuse on any MD5 match.  Unmanaged links only reuse an entry with the same URL, so a new URL
        // behaves as NO_REUSE for every strategy (another URL may have been overwritten or deleted since).
    }

    public static LinkReuseStrategy defaultReuseStrategy
            = LinkReuseStrategy.valueOf(System.getProperty("gor.link.versioned.reuse.strategy.default", "REUSE"));

    public static boolean allowOverwriteOfTargets
            = Boolean.parseBoolean(System.getProperty("gor.link.versioned.allow.overwrite", "true"));

    protected LinkFileV1(StreamSource source, LinkFileMeta meta, String content) {
        super(source, meta, content);
        checkDefaultMeta();
    }

    @Override
    protected List<LinkFileEntry> parseEntries(String content) {
        return LinkFileEntryV1.parse(content);
    }

    @Override
    public LinkFile appendEntry(String link, String md5, String info, int minSerial, FileReader reader) {
        lastAppend = AppendResult.NEW_DATA;
        var latestEntry = getLatestEntry();
        var entry = new LinkFileEntryV1(link, System.currentTimeMillis(), md5, Math.max(minSerial, getNextSerial()),
                LinkFileEntryInfo.normalizeUserInfo(info));
        validateEntry(entry, latestEntry, reader);
        entry = handleRepeatedEntries(entry, latestEntry, reader);
        if (entry != null) {
            entries.add(entry);
            markEntriesChanged();
        }
        return this;
    }

    @Override
    protected int undoIdenticalUpdates() {
        var latest = getLatestEntry();
        var info = LinkFileEntryInfo.parse(latest.info());
        var originalSerial = info.remove(LinkFileEntryInfo.KEY_ORIGINAL_SERIAL);
        var identicalUpdates = info.remove(LinkFileEntryInfo.KEY_IDENTICAL_UPDATES);
        if (originalSerial == null) {
            return 0;
        }
        // Don't guess on invalid values: removing the entry instead would change the data the link serves.
        int serial = parseManagedInt(LinkFileEntryInfo.KEY_ORIGINAL_SERIAL, originalSerial);
        int undone = identicalUpdates != null
                ? parseManagedInt(LinkFileEntryInfo.KEY_IDENTICAL_UPDATES, identicalUpdates)
                : latest.serial() - serial;  // Written before the count was kept (serials had no gaps then).
        if (undone <= 0) {
            return 0;
        }
        entries.set(entries.size() - 1, new LinkFileEntryV1(latest.url(), latest.timestamp(), latest.md5(),
                serial, LinkFileEntryInfo.format(info)));
        return undone;
    }

    private int parseManagedInt(String key, String value) {
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            throw new GorResourceException("Invalid %s '%s' in latest entry of link file".formatted(key, value),
                    source.getFullPath(), e);
        }
    }

    /**
     * Validate the entry to ensure it is of the correct type, format and does not violate integrity of the link file.
     * @param entry the link file entry to validate
     */
    private void validateEntry(LinkFileEntry entry, LinkFileEntry latestEntry, FileReader reader) {
        if (!(entry instanceof LinkFileEntryV1)) {
            throw new IllegalArgumentException("Invalid entry type: " + entry.getClass().getName());
        }
        if (entry.url() == null || entry.url().isEmpty()) {
            throw new IllegalArgumentException("Entry URL cannot be null or empty");
        }
        if (latestEntry != null && entry.serial() > 0 && latestEntry.serial() > 0
                && entry.serial() <= latestEntry.serial()) {
            throw new IllegalArgumentException(
                    "Entry serial %d must be greater than latest serial %d".formatted(entry.serial(), latestEntry.serial()));
        }
        if (latestEntry != null && entry.timestamp() > 0 && latestEntry.timestamp() > 0
                && entry.timestamp() < latestEntry.timestamp()) {
            log.warn("Entry timestamp {} is before latest entry timestamp {} in link file {}",
                    entry.timestamp(), latestEntry.timestamp(), source.getFullPath());
        }
        boolean isManaged = meta.getPropertyBool(HEADER_DATA_LIFECYCLE_MANAGED_KEY, false);
        if (!allowOverwriteOfTargets || isManaged) {
            for (LinkFileEntry existingEntry : entries) {
                if (isSameUrl(existingEntry, entry) && !canReuseEntryWithSameUrl(existingEntry, entry, reader)) {
                    throw new IllegalArgumentException("Duplicate entry URL: " + entry.url());
                }
            }
        }
    }

    private boolean canReuseEntryWithSameUrl(LinkFileEntry oldEntry, LinkFileEntry newEntry, FileReader reader) {
        // We can reuse an entry (same url) if the entries have the same underlying file (same MD5), as if not the
        // integrity of the versioned link file is violated (as the new entry file overwrites the old entry file,
        // but the old entry is still in the link file history).
        // BUT haven't we already ruined the integrity when we enter here!?

        if (!Strings.isNullOrEmpty(oldEntry.md5()) && !Strings.isNullOrEmpty(newEntry.md5())) {
            // Use md5 if available.
            return oldEntry.md5().equalsIgnoreCase(newEntry.md5());
        } else {
            // The old entry timestamp should be newer than the old file (as the file existed before the entry was added).
            // If the new file as timestamp larger the old entry timestamp, we assume it is a different underlying file.
            return reader == null || oldEntry.timestamp() >= reader.resolveUrl(newEntry.url()).getSourceMetadata().getLastModified();
        }
    }

    private LinkFileEntryV1 handleRepeatedEntries(LinkFileEntryV1 newEntry, LinkFileEntry latestEntry, FileReader reader) {
        var reuseStrategy = LinkReuseStrategy.valueOf(getMeta().getProperty(LinkFileMeta.HEADER_REUSE_STRATEGY_KEY, defaultReuseStrategy.name()));

        if (reuseStrategy == LinkFileV1.LinkReuseStrategy.NO_REUSE) {
            return newEntry; // No reuse, always create new entry and data.
        }

        var existingEntry = findReusableEntryByMD5(newEntry, latestEntry);
        if (existingEntry == null) {
            return newEntry; // No reusable entry with same MD5, create new entry and data.
        }

        // Can clean now we are not going to use the file, and it is managed so we should be able to delete it.
        var deletedUrl = cleanEntryDataIfManaged(newEntry, reader);
        lastAppend = new AppendResult(true, isSameUrl(existingEntry, newEntry) ? null : getDataPath(existingEntry), deletedUrl);

        boolean isLatest = existingEntry == latestEntry;
        if (reuseStrategy == LinkReuseStrategy.REUSE_SILENT && isLatest) {
            silentNoOp = true;
            return null;
        } else if (reuseStrategy == LinkReuseStrategy.REUSE && isLatest) {
            // Record that the update ran: new serial, but keep the timestamp (time travel picks the entry by it).
            // The new info is merged in, and the serial before the first identical update is kept for rollback.
            var info = LinkFileEntryInfo.parse(latestEntry.info());
            info.putIfAbsent(LinkFileEntryInfo.KEY_ORIGINAL_SERIAL, Integer.toString(latestEntry.serial()));
            info.put(LinkFileEntryInfo.KEY_IDENTICAL_UPDATES, Integer.toString(identicalUpdates(info, latestEntry) + 1));
            info.putAll(LinkFileEntryInfo.parse(newEntry.info()));
            entries.set(entries.size() - 1, new LinkFileEntryV1(latestEntry.url(), latestEntry.timestamp(),
                    latestEntry.md5(), newEntry.serial(), LinkFileEntryInfo.format(info)));
            markEntriesChanged();
            return null;
        } else {
            // Reuse the data, create new entry with same URL but new timestamp, serial and info.
            return new LinkFileEntryV1(existingEntry.url(), newEntry.timestamp(), existingEntry.md5(), newEntry.serial(), newEntry.info());
        }
    }

    /**
     * Identical updates recorded on the entry so far.  Entries written before the count was kept: the serial
     * difference (serials had no gaps then).
     */
    private int identicalUpdates(Map<String, String> info, LinkFileEntry entry) {
        var count = info.get(LinkFileEntryInfo.KEY_IDENTICAL_UPDATES);
        if (count != null) {
            return parseManagedInt(LinkFileEntryInfo.KEY_IDENTICAL_UPDATES, count);
        }
        var originalSerial = info.get(LinkFileEntryInfo.KEY_ORIGINAL_SERIAL);
        return entry.serial() - parseManagedInt(LinkFileEntryInfo.KEY_ORIGINAL_SERIAL, originalSerial);
    }

    /**
     * Find an entry with the same MD5 whose data can be reused, preferring the latest entry.
     */
    private LinkFileEntry findReusableEntryByMD5(LinkFileEntry entry, LinkFileEntry latestEntry) {
        if (Strings.isNullOrEmpty(entry.md5())) return null;
        if (latestEntry != null && isReusable(latestEntry, entry)) {
            return latestEntry;
        }
        for (int i = entries.size() - 1; i >= 0; i--) {
            if (isReusable(entries.get(i), entry)) {
                return entries.get(i);
            }
        }
        return null;
    }

    /**
     * The existing entry's data can be reused for the new entry if it has the same MD5 and either the link is
     * lifecycle managed (it owns its data, nothing else rewrites it) or the entry has the same URL (the new data was
     * written there).  Another URL of an unmanaged link may have been overwritten or deleted since.
     */
    private boolean isReusable(LinkFileEntry existingEntry, LinkFileEntry newEntry) {
        if (Strings.isNullOrEmpty(existingEntry.md5()) || !existingEntry.md5().equalsIgnoreCase(newEntry.md5())) {
            return false;
        }
        return getMeta().getPropertyBool(HEADER_DATA_LIFECYCLE_MANAGED_KEY, false)
                || isSameUrl(existingEntry, newEntry);
    }

    private LinkFileEntry findExistingEntryByUrl(LinkFileEntry entry) {
        for (LinkFileEntry existingEntry : entries) {
            if (isSameUrl(existingEntry, entry)) {
                return existingEntry;
            }
        }
        return null;
    }

    /**
     * Delete the data of an entry that will not be used (an existing entry has the same MD5), if the link is lifecycle
     * managed and no entry points at it.
     *
     * @param candiateEntry     entry with the same MD5 as an existing entry, and thus candidate for reuse of the underlying data.
     * @return the path deleted, or null if nothing was deleted (no file, or the reader refused, e.g. outside the
     *         project's write locations).
     */
    private String cleanEntryDataIfManaged(LinkFileEntry candiateEntry, FileReader reader) {
        if (getMeta().getPropertyBool(LinkFileMeta.HEADER_DATA_LIFECYCLE_MANAGED_KEY, false)
                && findExistingEntryByUrl(candiateEntry) == null) {
            // The file is not used by any existing entry, and the data is managed, we can safely delete it.
            var url = getDataPath(candiateEntry);
            try {
                if (reader.exists(url)) {
                    reader.delete(url);
                    return url;
                }
            } catch (Exception e) {
                log.warn("Failed to delete data for existing entry with same MD5: " + url, e);
            }
        }
        return null;
    }

    @Override
    public List<String> checkIntegrity() {
        var violations = new ArrayList<String>();
        int prevSerial = -1;
        long prevTimestamp = -1;
        var urlToMd5 = new HashMap<String, String>();

        for (var entry : entries) {
            if (entry.serial() > 0 && prevSerial > 0 && entry.serial() <= prevSerial) {
                violations.add("Entry serial %d is not greater than previous serial %d (url: %s)"
                        .formatted(entry.serial(), prevSerial, entry.url()));
            }
            if (entry.serial() > 0) prevSerial = entry.serial();

            if (prevTimestamp > 0 && entry.timestamp() > 0 && entry.timestamp() < prevTimestamp) {
                violations.add("Entry timestamp %d is before previous timestamp %d (url: %s)"
                        .formatted(entry.timestamp(), prevTimestamp, entry.url()));
            }
            if (entry.timestamp() > 0) prevTimestamp = entry.timestamp();

            if (!Strings.isNullOrEmpty(entry.md5())) {
                var existingMd5 = urlToMd5.get(entry.url());
                if (existingMd5 != null && !existingMd5.equalsIgnoreCase(entry.md5())) {
                    violations.add("URL '%s' appears with different MD5 values (%s vs %s)"
                            .formatted(entry.url(), existingMd5, entry.md5()));
                }
                urlToMd5.put(entry.url(), entry.md5());
            }
        }
        return violations;
    }

    private void checkDefaultMeta() {
        if (!meta.getVersion().equals(VERSION)) {
            meta.loadAndMergeMeta(getDefaultMetaContent());
        }
    }

    public static String getDefaultMetaContent() {
        return String.format("""
                ## SERIAL = 0
                ## VERSION = %s
                %s
                """, VERSION, DEFAULT_TABLE_HEADER);
    }
}
