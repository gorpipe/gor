package org.gorpipe.gornew.logical;

import org.gorpipe.gornew.api.Schema;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Resolves a GOR column-list option — the argument to {@code -gc}, {@code -ic}, {@code -fc},
 * {@code -sc} and friends — into column names, the way old gorpipe's columnsFromHeader does.
 *
 * Accepts comma- or semicolon-separated entries, each of which is a column name
 * (case-insensitive), a 1-based column number, a {@code from-to} range of either, or a name ending
 * in {@code *} to match by prefix. A leading {@code #} on a number is ignored, as in old gorpipe.
 */
public final class ColumnSpecs {

    private ColumnSpecs() {}

    public static List<String> resolve(String spec, Schema schema) {
        Set<String> out = new LinkedHashSet<>();
        for (String raw : spec.split("[,;]")) {
            String entry = raw.trim();
            if (entry.isEmpty()) {
                throw new IllegalArgumentException("Empty entry in column list: " + spec);
            }
            if (entry.endsWith("*")) {
                String prefix = entry.substring(0, entry.length() - 1).toUpperCase();
                for (var f : schema.fields()) {
                    if (f.name().toUpperCase().startsWith(prefix)) out.add(f.name());
                }
                continue;
            }
            int dash = entry.indexOf('-', 1);
            if (dash > 0) {
                int from = index(entry.substring(0, dash), schema);
                String toPart = entry.substring(dash + 1).trim();
                int to = toPart.isEmpty() ? schema.size() - 1 : index(toPart, schema);
                if (to < from) throw new IllegalArgumentException("Reversed column range: " + entry);
                for (int i = from; i <= to; i++) out.add(schema.field(i).name());
                continue;
            }
            out.add(schema.field(index(entry, schema)).name());
        }
        return new ArrayList<>(out);
    }

    /** Resolves one entry to a 0-based column index. */
    private static int index(String entry, Schema schema) {
        String e = entry.trim();
        if (e.startsWith("#")) e = e.substring(1);
        try {
            // Column numbers are 1-based in GOR options.
            int oneBased = Integer.parseInt(e);
            int idx = oneBased - 1;
            if (idx < 0 || idx >= schema.size()) {
                throw new IllegalArgumentException("Column number " + oneBased + " is out of range 1.."
                        + schema.size());
            }
            return idx;
        } catch (NumberFormatException notANumber) {
            int idx = schema.indexOf(e);
            if (idx < 0) {
                throw new IllegalArgumentException("Unknown column '" + entry + "'; available: "
                        + schema.fields().stream().map(org.gorpipe.gornew.api.Field::name).toList());
            }
            return idx;
        }
    }
}
