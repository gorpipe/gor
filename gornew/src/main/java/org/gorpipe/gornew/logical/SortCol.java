package org.gorpipe.gornew.logical;

/**
 * One entry of SORT's {@code -c} column list. These are tie-breakers: old gorpipe always orders on
 * (chrom, pos) first and only consults these columns when both are equal.
 *
 * Suffixes on the column name select the ordering — {@code :r} reverse, {@code :n} numeric,
 * {@code :rn} / {@code :nr} both.
 */
public record SortCol(String name, boolean reverse, boolean numeric) {

    public static SortCol parse(String spec) {
        String s = spec.trim();
        String lower = s.toLowerCase();
        if (lower.endsWith(":rn") || lower.endsWith(":nr")) {
            return new SortCol(s.substring(0, s.length() - 3), true, true);
        }
        if (lower.endsWith(":r")) {
            return new SortCol(s.substring(0, s.length() - 2), true, false);
        }
        if (lower.endsWith(":n")) {
            return new SortCol(s.substring(0, s.length() - 2), false, true);
        }
        return new SortCol(s, false, false);
    }

    @Override
    public String toString() {
        return name + (reverse || numeric ? ":" + (reverse ? "r" : "") + (numeric ? "n" : "") : "");
    }
}
