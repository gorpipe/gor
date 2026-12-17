package org.gorpipe.gornew.sources;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Parses a `.gori` index companion file produced by old gorpipe for BGZF `.gorz` files.
 * Format (GORIv1/GORIv2):
 * <pre>
 * ## fileformat=GORIv2
 * chr\tpos\tvirtualFilePointer
 * chr1\t100\t1234
 * chr1\t200\t5678
 * chr2\t50\t9012
 * </pre>
 *
 * The virtualFilePointer is a BGZF virtual offset suitable for `BlockCompressedInputStream.seek`.
 * Exposes:
 *  - `chromosomes()` — ordered list of chromosomes present.
 *  - `firstVfpFor(chr)` — vfp for the first entry in a chromosome (use as seek target), or -1.
 *  - `entries()` — flat list of (chr, pos, vfp) entries in file order.
 */
public final class GoriIndex {

    public record Entry(String chr, int pos, long vfp) {}

    private final List<Entry> entries;
    private final Map<String, Long> firstVfpByChrom;
    private final List<String> chromosomes;

    public GoriIndex(List<Entry> entries) {
        this.entries = List.copyOf(entries);
        this.firstVfpByChrom = new HashMap<>();
        List<String> chrs = new ArrayList<>();
        for (Entry e : entries) {
            if (!firstVfpByChrom.containsKey(e.chr)) {
                firstVfpByChrom.put(e.chr, e.vfp);
                chrs.add(e.chr);
            }
        }
        this.chromosomes = List.copyOf(chrs);
    }

    public static GoriIndex load(Path path) {
        List<Entry> entries = new ArrayList<>();
        try (BufferedReader r = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            String line;
            while ((line = r.readLine()) != null) {
                if (line.startsWith("#")) continue;
                String[] cols = line.split("\t");
                if (cols.length < 3) continue;
                try {
                    entries.add(new Entry(cols[0], Integer.parseInt(cols[1]), Long.parseLong(cols[2])));
                } catch (NumberFormatException ignored) {
                    // Skip malformed lines
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read .gori index " + path, e);
        }
        return new GoriIndex(entries);
    }

    public List<String> chromosomes() {
        return chromosomes;
    }

    public long firstVfpFor(String chr) {
        Long v = firstVfpByChrom.get(chr);
        return v == null ? -1L : v;
    }

    public List<Entry> entries() {
        return entries;
    }

    public int size() {
        return entries.size();
    }
}
