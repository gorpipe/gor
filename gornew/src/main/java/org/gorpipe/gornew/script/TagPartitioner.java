package org.gorpipe.gornew.script;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Groups a dictionary's tags into PARTGOR partitions.
 *
 * Buckets are the unit of grouping: tags that share a bucket share a file, so keeping them
 * together is what makes PARTGOR cheaper than reading per tag. How buckets are then combined
 * changes only how many queries run in parallel — every tag lands in exactly one partition either
 * way, so the rows produced are the same whichever split method is chosen. gornew therefore
 * balances by tag count rather than reproducing old gorpipe's sizing heuristic exactly.
 */
public final class TagPartitioner {

    /** Which split option was given, if any. */
    public enum Method { NONE, PARTS, PART_SIZE, PART_SCALE }

    private TagPartitioner() {}

    /**
     * @param bucketTags bucket to its tags
     * @param method     split method
     * @param value      the split option's argument; ignored for {@link Method#NONE}
     * @return partition name to the tags it covers, in a stable order
     */
    public static Map<String, List<String>> partition(Map<String, List<String>> bucketTags,
                                                      Method method, double value) {
        List<List<String>> buckets = new ArrayList<>(bucketTags.values());
        buckets.removeIf(List::isEmpty);
        if (buckets.isEmpty()) return Map.of();

        int target = switch (method) {
            case NONE -> buckets.size();
            case PARTS -> Math.max(1, (int) Math.round(value));
            case PART_SCALE -> Math.max(1, (int) Math.ceil(buckets.size() * value));
            case PART_SIZE -> {
                int totalTags = buckets.stream().mapToInt(List::size).sum();
                int size = Math.max(1, (int) Math.round(value));
                yield Math.max(1, (int) Math.ceil(totalTags / (double) size));
            }
        };

        List<List<String>> units = method == Method.PART_SIZE
                ? splitToMaxSize(buckets, Math.max(1, (int) Math.round(value)))
                : buckets;

        return combine(units, Math.min(target, Math.max(1, units.size())));
    }

    /** Breaks buckets down so no piece holds more than {@code maxSize} tags. */
    private static List<List<String>> splitToMaxSize(List<List<String>> buckets, int maxSize) {
        List<List<String>> out = new ArrayList<>();
        for (List<String> bucket : buckets) {
            for (int i = 0; i < bucket.size(); i += maxSize) {
                out.add(new ArrayList<>(bucket.subList(i, Math.min(bucket.size(), i + maxSize))));
            }
        }
        return out;
    }

    /** Distributes units across {@code target} partitions, largest first onto the smallest so far. */
    private static Map<String, List<String>> combine(List<List<String>> units, int target) {
        List<List<String>> parts = new ArrayList<>(target);
        for (int i = 0; i < target; i++) parts.add(new ArrayList<>());

        List<List<String>> sorted = new ArrayList<>(units);
        sorted.sort((a, b) -> Integer.compare(b.size(), a.size()));
        for (List<String> unit : sorted) {
            List<String> smallest = parts.get(0);
            for (List<String> p : parts) {
                if (p.size() < smallest.size()) smallest = p;
            }
            smallest.addAll(unit);
        }

        Map<String, List<String>> out = new LinkedHashMap<>();
        int i = 0;
        for (List<String> p : parts) {
            if (p.isEmpty()) continue;
            out.put("p" + i++, p);
        }
        return out;
    }
}
