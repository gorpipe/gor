package org.gorpipe.gornew.script;

import org.gorpipe.gornew.sources.GordDictionary;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Expands PARTGOR into one query per tag partition, the way old gorpipe's macro does.
 *
 * {@code partgor -dict d.gord -parts 4 <(gor [x] -f #{tags} | ...)} becomes a CREATE per
 * partition, each with {@code #{tags}} replaced by that partition's tags, followed by a merge of
 * the parts. Any steps written after the nested query are applied to the merged result.
 *
 * This runs before inline subqueries are rewritten into anonymous CREATEs, because the nested
 * query text has to still be intact for the tag substitution.
 */
public final class PartGorExpansion {

    private static final String TAGS_PLACEHOLDER = "#{tags}";
    private static final AtomicInteger COUNTER = new AtomicInteger();

    private PartGorExpansion() {}

    /** Rewrites every partgor statement in the script source; other text passes through. */
    public static String expand(String source, Path projectRoot) {
        if (!containsPartgor(source)) return source;

        StringBuilder out = new StringBuilder();
        for (String statement : splitTopLevel(source)) {
            String trimmed = statement.trim();
            if (trimmed.isEmpty()) continue;
            String createName = null;
            String body = trimmed;
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("(?is)^\\s*create\\s+([A-Za-z_][A-Za-z_0-9]*)\\s*=\\s*(.*)$")
                    .matcher(trimmed);
            if (m.matches()) {
                createName = m.group(1);
                body = m.group(2).trim();
            }
            if (!startsWithPartgor(body)) {
                out.append(statement).append(";\n");
                continue;
            }
            String expanded = expandOne(body, projectRoot, out);
            if (createName != null) {
                out.append("create ").append(createName).append(" = ").append(expanded).append(";\n");
            } else {
                out.append(expanded).append(";\n");
            }
        }
        return out.toString();
    }

    private static boolean containsPartgor(String source) {
        return source.toLowerCase().contains("partgor");
    }

    private static boolean startsWithPartgor(String body) {
        String lower = body.toLowerCase();
        return lower.startsWith("partgor ") || lower.equals("partgor");
    }

    /**
     * Expands one partgor statement, appending its per-partition CREATEs to {@code out} and
     * returning the query that merges them.
     */
    private static String expandOne(String body, Path projectRoot, StringBuilder out) {
        String rest = body.substring("partgor".length()).trim();

        int nestedStart = rest.indexOf("<(");
        if (nestedStart < 0) {
            throw new IllegalArgumentException(
                    "PartGor requires a nested query as input. Current input is: " + rest);
        }
        NestedSpan span = findNested(rest, nestedStart);
        String nested = rest.substring(span.contentStart(), span.contentEnd()).trim();
        String optionText = rest.substring(0, nestedStart).trim();
        String trailing = rest.substring(span.after()).trim();

        if (!nested.contains(TAGS_PLACEHOLDER)) {
            throw new IllegalArgumentException(
                    "PartGor's nested query must contain the " + TAGS_PLACEHOLDER + " placeholder: " + nested);
        }

        Options opts = parseOptions(optionText);
        Path dictPath = Paths.get(opts.dict);
        if (!dictPath.isAbsolute()) dictPath = projectRoot.resolve(dictPath);
        GordDictionary dict = GordDictionary.load(dictPath);

        Set<String> filter = new LinkedHashSet<>(opts.tags);
        if (!filter.isEmpty()) {
            Set<String> known = dict.allTags();
            List<String> missing = filter.stream().filter(t -> !known.contains(t)).toList();
            if (!missing.isEmpty()) {
                throw new IllegalArgumentException(
                        "Error in tag set - tags are not found in the dictionary: " + missing);
            }
        }

        Map<String, List<String>> partitions =
                TagPartitioner.partition(dict.bucketTags(filter), opts.method, opts.value);
        if (partitions.isEmpty()) {
            throw new IllegalArgumentException("PartGor produced no partitions from " + dictPath);
        }

        String prefix = "partgor_" + COUNTER.incrementAndGet() + "_";
        List<String> partNames = new ArrayList<>(partitions.size());
        for (Map.Entry<String, List<String>> e : partitions.entrySet()) {
            String name = prefix + e.getKey();
            String tags = String.join(",", e.getValue());
            out.append("create ").append(name).append(" = ")
               .append(nested.replace(TAGS_PLACEHOLDER, tags)).append(";\n");
            partNames.add(name);
        }

        StringBuilder merged = new StringBuilder("gor [").append(partNames.get(0)).append(']');
        for (int i = 1; i < partNames.size(); i++) {
            merged.append(" | merge [").append(partNames.get(i)).append(']');
        }
        if (!trailing.isEmpty()) {
            merged.append(trailing.startsWith("|") ? " " : " | ").append(trailing);
        }
        return merged.toString();
    }

    private record NestedSpan(int contentStart, int contentEnd, int after) {}

    /**
     * Locates the nested query opened by the {@code <(} at {@code start}. Old gorpipe closes it
     * with a plain {@code )} while gornew's own script parser writes {@code )>}; both are accepted
     * here so an old query pastes in unchanged.
     */
    private static NestedSpan findNested(String s, int start) {
        int depth = 0;
        boolean inSingle = false;
        for (int i = start + 1; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\'') inSingle = !inSingle;
            if (inSingle) continue;
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
                if (depth == 0) {
                    int after = i + 1;
                    if (after < s.length() && s.charAt(after) == '>') after++;
                    return new NestedSpan(start + 2, i, after);
                }
            }
        }
        throw new IllegalArgumentException("Unmatched <( in partgor input: " + s);
    }

    private record Options(String dict, List<String> tags, TagPartitioner.Method method, double value) {}

    private static Options parseOptions(String text) {
        String dict = null;
        List<String> tags = new ArrayList<>();
        TagPartitioner.Method method = TagPartitioner.Method.NONE;
        double value = -1;

        List<String> tokens = splitOnWhitespace(text);
        for (int i = 0; i < tokens.size(); i++) {
            String tok = tokens.get(i).toLowerCase();
            String next = i + 1 < tokens.size() ? tokens.get(i + 1) : null;
            switch (tok) {
                case "-dict" -> {
                    require(next, "-dict");
                    dict = next;
                    i++;
                }
                case "-f" -> {
                    require(next, "-f");
                    for (String t : next.split(",")) if (!t.isBlank()) tags.add(t.trim());
                    i++;
                }
                case "-ff", "-nf", "-fs", "-s", "-p" -> {
                    require(next, tok);
                    if (tok.equals("-ff")) {
                        throw new IllegalArgumentException(
                                "partgor -ff (tag file) is not supported by gornew yet; use -f");
                    }
                    i++;
                }
                case "-parts", "-partsize", "-partscale" -> {
                    require(next, tok);
                    if (method != TagPartitioner.Method.NONE) {
                        throw new IllegalArgumentException("Error in split method - only one split "
                                + "method can be defined for partgor. Use -parts, -partsize or -partscale");
                    }
                    method = switch (tok) {
                        case "-parts" -> TagPartitioner.Method.PARTS;
                        case "-partsize" -> TagPartitioner.Method.PART_SIZE;
                        default -> TagPartitioner.Method.PART_SCALE;
                    };
                    value = Double.parseDouble(next);
                    i++;
                }
                case "-gordfolder" -> { /* output layout only; nothing to do here */ }
                default -> throw new IllegalArgumentException("Unknown partgor option: " + tokens.get(i));
            }
        }
        if (dict == null) {
            throw new IllegalArgumentException("Error in dictionary file - file missing. Use partgor "
                    + "with -dict and reference a dictionary file");
        }
        return new Options(dict, tags, method, value);
    }

    private static void require(String value, String option) {
        if (value == null) throw new IllegalArgumentException(option + " requires a value");
    }

    private static List<String> splitOnWhitespace(String s) {
        List<String> out = new ArrayList<>();
        for (String part : s.trim().split("\\s+")) {
            if (!part.isEmpty()) out.add(part);
        }
        return out;
    }

    /** Splits on semicolons that are not inside a nested query or a quoted string. */
    private static List<String> splitTopLevel(String source) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        int depth = 0;
        boolean inSingle = false;
        for (int i = 0; i < source.length(); i++) {
            char c = source.charAt(i);
            if (c == '\'') inSingle = !inSingle;
            if (!inSingle) {
                if (c == '<' && i + 1 < source.length() && source.charAt(i + 1) == '(') depth++;
                else if (c == ')' && i + 1 < source.length() && source.charAt(i + 1) == '>') depth--;
                if (c == ';' && depth <= 0) {
                    out.add(cur.toString());
                    cur.setLength(0);
                    continue;
                }
            }
            cur.append(c);
        }
        if (!cur.isEmpty()) out.add(cur.toString());
        return out;
    }
}
