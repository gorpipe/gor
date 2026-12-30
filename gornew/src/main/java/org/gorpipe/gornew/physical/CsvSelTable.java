package org.gorpipe.gornew.physical;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * CSVSEL's tags, as old gorpipe's {@code PnBucketParsing.parse(buckets).filter(selected)} has
 * them: the selected tags in the order the selection lists them (a tag listed twice is output
 * twice, one starting {@code #deleted#} not at all), each with the bucket it is in and its place
 * among that bucket's tags in the bucket file — which is where its value lies in the bucket's
 * row of values. A bucket none of whose tags is selected is not in the table, and its rows are
 * passed over.
 */
public final class CsvSelTable {
    private final String[] tags;
    private final int[] tagBucket;
    private final int[] tagPlace;
    private final Map<String, Integer> buckets;

    private CsvSelTable(String[] tags, int[] tagBucket, int[] tagPlace, Map<String, Integer> buckets) {
        this.tags = tags;
        this.tagBucket = tagBucket;
        this.tagPlace = tagPlace;
        this.buckets = buckets;
    }

    /**
     * The table from the bucket file's lines of {@code tag<TAB>bucket} after its first
     * {@code bucketSkip} lines, and the selection's lines of one tag each after its first
     * {@code tagSkip}; or null where old gorpipe would answer otherwise than this table does, so
     * that it is left to old gorpipe: a bucket line with no tab, a tag in the bucket file twice,
     * a selected tag the bucket file does not have, or a selection line holding a tab, which old
     * gorpipe takes whole for the tag's name.
     */
    public static CsvSelTable read(Path bucketFile, int bucketSkip, Path tagFile, int tagSkip) {
        Map<String, Integer> tagIndex = new HashMap<>();
        List<String> tagBucketName = new ArrayList<>();
        List<Integer> tagPlaceInBucket = new ArrayList<>();
        Map<String, Integer> bucketSize = new HashMap<>();
        for (String line : lines(bucketFile, bucketSkip)) {
            int tab = line.indexOf('\t');
            if (tab < 0) return null;
            String tag = line.substring(0, tab);
            String bucket = line.substring(tab + 1);
            if (tagIndex.putIfAbsent(tag, tagIndex.size()) != null) return null;
            int place = bucketSize.merge(bucket, 1, Integer::sum) - 1;
            tagBucketName.add(bucket);
            tagPlaceInBucket.add(place);
        }
        List<String> out = new ArrayList<>();
        List<Integer> outBucket = new ArrayList<>();
        List<Integer> outPlace = new ArrayList<>();
        Map<String, Integer> buckets = new HashMap<>();
        for (String tag : lines(tagFile, tagSkip)) {
            if (tag.startsWith("#deleted#")) continue;
            if (tag.indexOf('\t') >= 0) return null;
            Integer at = tagIndex.get(tag);
            if (at == null) return null;
            String bucket = tagBucketName.get(at);
            outBucket.add(buckets.computeIfAbsent(bucket, b -> buckets.size()));
            outPlace.add(tagPlaceInBucket.get(at));
            out.add(tag);
        }
        return new CsvSelTable(out.toArray(String[]::new),
                outBucket.stream().mapToInt(Integer::intValue).toArray(),
                outPlace.stream().mapToInt(Integer::intValue).toArray(), Map.copyOf(buckets));
    }

    private static List<String> lines(Path file, int skip) {
        List<String> out = new ArrayList<>();
        try (BufferedReader r = new BufferedReader(
                new InputStreamReader(Files.newInputStream(file), StandardCharsets.UTF_8))) {
            for (int i = 0; i < skip; i++) r.readLine();
            String line;
            while ((line = r.readLine()) != null) out.add(line);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read " + file, e);
        }
        return out;
    }

    /** How many tags are output, in order. */
    public int tagCount() {
        return tags.length;
    }

    public String tag(int t) {
        return tags[t];
    }

    /** The bucket, by its number in this table, that tag {@code t} is in. */
    public int bucketOf(int t) {
        return tagBucket[t];
    }

    /** Where tag {@code t}'s value lies among its bucket's values. */
    public int placeOf(int t) {
        return tagPlace[t];
    }

    /** How many buckets hold a selected tag. */
    public int bucketCount() {
        return buckets.size();
    }

    /** The number of the bucket of this name, or -1 for one that holds no selected tag. */
    public int bucket(String name) {
        Integer b = buckets.get(name);
        return b == null ? -1 : b;
    }
}
