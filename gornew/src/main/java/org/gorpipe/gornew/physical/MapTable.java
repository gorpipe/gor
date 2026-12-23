package org.gorpipe.gornew.physical;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * The lines of a MAP's text file by key, as old gorpipe's {@code getSingleHashMap} builds them:
 * a line's first {@code keys} cells joined by tabs are its key — upper-cased when the match
 * ignores case — and its {@code outIdx} cells the values. A line with fewer than
 * {@code keys + outIdx.length} cells is passed over; a key on more than one line has its values
 * joined by commas, column by column — or, for MULTIMAP ({@code multi}), as its
 * {@code getMultiHashMap} keeps them, one entry per line, in the file's order.
 *
 * Read once, when first asked for, by whichever plan asks first.
 */
public final class MapTable implements Supplier<Map<String, MapTable.Entry>> {

    /**
     * One key's values: as text, tab-separated, and each cell's end within it; for MULTIMAP, the
     * next line's of the same key in {@code more}, or null.
     */
    public record Entry(byte[] bytes, int[] ends, Entry more) {
        static Entry of(String[] values) {
            return of(values, null);
        }

        static Entry of(String[] values, Entry more) {
            byte[] b = String.join("\t", values).getBytes(StandardCharsets.UTF_8);
            int[] ends = new int[values.length];
            int at = 0;
            for (int i = 0; i < values.length; i++) {
                at += values[i].getBytes(StandardCharsets.UTF_8).length;
                ends[i] = at;
                at++;
            }
            return new Entry(b, ends, more);
        }
    }

    private final Path file;
    private final int skipLines;
    private final int keys;
    private final int[] outIdx;
    private final boolean caseInsensitive;
    private final boolean multi;
    private volatile Map<String, Entry> table;

    /** @param skipLines the lines before the first row: any {@code ##} lines, and the header */
    public MapTable(Path file, int skipLines, int keys, int[] outIdx, boolean caseInsensitive) {
        this(file, skipLines, keys, outIdx, caseInsensitive, false);
    }

    /** @param multi each line of a key its own entry, as MULTIMAP has them, rather than joined */
    public MapTable(Path file, int skipLines, int keys, int[] outIdx, boolean caseInsensitive,
                    boolean multi) {
        this.multi = multi;
        this.file = file;
        this.skipLines = skipLines;
        this.keys = keys;
        this.outIdx = outIdx.clone();
        this.caseInsensitive = caseInsensitive;
    }

    @Override
    public Map<String, Entry> get() {
        Map<String, Entry> t = table;
        if (t == null) {
            synchronized (this) {
                t = table;
                if (t == null) table = t = load();
            }
        }
        return t;
    }

    private Map<String, Entry> load() {
        Map<String, String[]> values = new HashMap<>();
        Map<String, java.util.List<String[]>> lines = multi ? new HashMap<>() : null;
        int need = keys + outIdx.length;
        // A byte that is not UTF-8 reads as U+FFFD, as old gorpipe reads it, rather than failing.
        try (BufferedReader r = new BufferedReader(
                new InputStreamReader(Files.newInputStream(file), StandardCharsets.UTF_8))) {
            for (int i = 0; i < skipLines; i++) r.readLine();
            String line;
            while ((line = r.readLine()) != null) {
                String[] cols = line.split("\t", -1);
                if (cols.length < need) continue;
                StringBuilder k = new StringBuilder(cols[0]);
                for (int i = 1; i < keys; i++) k.append('\t').append(cols[i]);
                String key = caseInsensitive ? k.toString().toUpperCase() : k.toString();
                String[] v = new String[outIdx.length];
                for (int i = 0; i < v.length; i++) v[i] = outIdx[i] < cols.length ? cols[outIdx[i]] : "";
                if (multi) {
                    lines.computeIfAbsent(key, x -> new java.util.ArrayList<>(1)).add(v);
                    continue;
                }
                String[] had = values.get(key);
                if (had == null) {
                    values.put(key, v);
                } else {
                    for (int i = 0; i < had.length; i++) had[i] = had[i] + "," + v[i];
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read " + file, e);
        }
        if (multi) {
            Map<String, Entry> out = new HashMap<>(lines.size() * 4 / 3 + 1);
            lines.forEach((k, vs) -> {
                Entry chain = null;
                for (int i = vs.size() - 1; i >= 0; i--) chain = Entry.of(vs.get(i), chain);
                out.put(k, chain);
            });
            return out;
        }
        Map<String, Entry> out = new HashMap<>(values.size() * 4 / 3 + 1);
        values.forEach((k, v) -> out.put(k, Entry.of(v)));
        return out;
    }
}
