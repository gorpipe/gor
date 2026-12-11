package org.gorpipe.gornew.sources;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A parsed {@code .gord} dictionary.
 *
 * Each line is {@code <file>[|<bucket>]\t<tag>[,<tag>...]} plus optional further columns. A line
 * whose file part is {@code <file>|D|<bucket>} marks the file deleted and is skipped, as in old
 * gorpipe ({@code GorDictionaryEntry.parseEntry}). Entries
 * with no bucket belong to the unbucketed group, spelled as the empty bucket name.
 */
public final class GordDictionary {

    /** One dictionary line: the data file it points at, its bucket, and the tags it carries. */
    public record Entry(String file, String bucket, List<String> tags) {
        public Entry {
            tags = List.copyOf(tags);
        }
    }

    private final Path path;
    private final List<Entry> entries;

    private GordDictionary(Path path, List<Entry> entries) {
        this.path = path;
        this.entries = List.copyOf(entries);
    }

    public static GordDictionary load(Path path) {
        List<Entry> entries = new ArrayList<>();
        try {
            for (String line : Files.readAllLines(path, StandardCharsets.UTF_8)) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#")) continue;
                String[] cols = trimmed.split("\t");
                if (cols.length < 2) {
                    throw new IllegalArgumentException(
                            "Dictionary has only one column and no tags. Check " + path);
                }
                String filePart = cols[0];
                String bucket = "";
                int sep = filePart.indexOf('|');
                if (sep >= 0) {
                    // "<file>|<flags>|<bucket>", the flags one letter: D marks the file deleted.
                    boolean flagged = filePart.length() - sep > 2 && filePart.charAt(sep + 2) == '|';
                    if (flagged && Character.toLowerCase(filePart.charAt(sep + 1)) == 'd') continue;
                    bucket = filePart.substring(sep + (flagged ? 3 : 1));
                    filePart = filePart.substring(0, sep);
                }
                List<String> tags = new ArrayList<>();
                for (String t : cols[1].split(",")) {
                    if (!t.isBlank()) tags.add(t.trim());
                }
                entries.add(new Entry(filePart, bucket, tags));
            }
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read .gord dictionary " + path, e);
        }
        if (entries.isEmpty()) throw new IllegalArgumentException("Empty .gord dictionary: " + path);
        return new GordDictionary(path, entries);
    }

    public Path path() {
        return path;
    }

    public List<Entry> entries() {
        return entries;
    }

    /** Every tag in the dictionary, in file order. */
    public Set<String> allTags() {
        Set<String> tags = new LinkedHashSet<>();
        for (Entry e : entries) tags.addAll(e.tags());
        return tags;
    }

    /**
     * Bucket to tags, restricted to {@code filter} when it is non-empty. Buckets that end up with
     * no tags are dropped.
     */
    public Map<String, List<String>> bucketTags(Set<String> filter) {
        Map<String, List<String>> out = new LinkedHashMap<>();
        for (Entry e : entries) {
            for (String tag : e.tags()) {
                if (!filter.isEmpty() && !filter.contains(tag)) continue;
                out.computeIfAbsent(e.bucket(), k -> new ArrayList<>()).add(tag);
            }
        }
        return out;
    }

    /** Files whose tags intersect {@code filter}; every file when the filter is empty. */
    public List<String> filesForTags(Set<String> filter) {
        List<String> out = new ArrayList<>();
        for (Entry e : entries) {
            if (filter.isEmpty() || e.tags().stream().anyMatch(filter::contains)) {
                out.add(e.file());
            }
        }
        return out;
    }
}
