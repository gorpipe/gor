package org.gorpipe.gornew.logical;

import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.flow.ColumnRef;
import org.gorpipe.gornew.flow.Flows;
import org.gorpipe.gornew.flow.InputFlow;
import org.gorpipe.gornew.flow.OutColumn;
import org.gorpipe.gornew.flow.RowEffect;
import org.gorpipe.gornew.flow.StepFlow;

import java.util.ArrayList;
import java.util.List;

/** What the joins have in common, as far as columns go. */
final class Joins {

    private Joins() {}

    /** The characters old gorpipe does not keep in a column name, each written as {@code x}. */
    private static final String BAD_SYMBOLS = "\\/*+-'$;,";

    /**
     * The names of a join's output: the left columns, then the right's after its Chrom and Pos,
     * made a valid header as old gorpipe makes one. A character it does not keep in a name becomes
     * {@code x}, and a name already used, ignoring case, has {@code x} added until it is not — so
     * a self join's right columns come out as {@code Refx}, {@code Altx} and so on.
     */
    static List<String> outputNames(Schema left, Schema right) {
        List<String> names = new ArrayList<>(left.size() + Math.max(0, right.size() - 2));
        for (int i = 0; i < left.size(); i++) names.add(left.field(i).name());
        for (int i = 2; i < right.size(); i++) names.add(right.field(i).name());
        return validHeader(names);
    }

    /**
     * Column names made a valid header as old gorpipe makes one: a character it does not keep in
     * a name becomes {@code x}, and a name already used, ignoring case, has {@code x} added until
     * it is not.
     */
    static List<String> validHeader(List<String> names) {
        java.util.Set<String> used = new java.util.HashSet<>();
        List<String> out = new ArrayList<>(names.size());
        for (String name : names) {
            StringBuilder sb = new StringBuilder(name);
            for (int k = 0; k < sb.length(); k++) {
                if (BAD_SYMBOLS.indexOf(sb.charAt(k)) >= 0) sb.setCharAt(k, 'x');
            }
            String column = sb.toString();
            while (!used.add(column.toUpperCase(java.util.Locale.ROOT))) column = column + "x";
            out.add(column);
        }
        return out;
    }

    /**
     * The left columns whole, then the right's after its Chrom and Pos, named by
     * {@link #outputNames}; the positions read on both sides, and with {@code rightAlt} the right
     * side's fourth column too.
     */
    static StepFlow flow(String command, String step, List<Schema> inputs, boolean rightAlt) {
        Schema left = inputs.get(0);
        Schema right = inputs.get(1);
        List<String> names = outputNames(left, right);
        List<OutColumn> out = new ArrayList<>(right.size() + left.size());
        for (int i = 0; i < left.size(); i++) {
            out.add(OutColumn.carried(names.get(i), new ColumnRef(0, i, left.field(i).name())));
        }
        for (int i = 2; i < right.size(); i++) {
            out.add(OutColumn.carried(names.get(left.size() + i - 2),
                    new ColumnRef(1, i, right.field(i).name())));
        }
        List<String> rightUsed = new ArrayList<>(Flows.genomicKey(right));
        if (rightAlt && right.size() > 3) rightUsed.add(right.field(3).name());
        return new StepFlow(command, step,
                List.of(new InputFlow(Flows.names(left), Flows.genomicKey(left)),
                        new InputFlow(Flows.names(right), rightUsed, Flows.genomicKey(right))),
                withNaming(out, null), RowEffect.PAIRED);
    }

    /**
     * Each output column with the earlier ones whose names decide its own: those that, ignoring
     * case, bad symbols and trailing {@code x}s, have the same name. Were the left {@code Count}
     * pruned, the right one would come out as {@code Count} instead of {@code Countx}, so a
     * needed {@code Countx} keeps the left {@code Count} too. The names compared are the ones
     * the columns have before they are made valid, {@code rawNames}, or their sources' when null.
     */
    static List<OutColumn> withNaming(List<OutColumn> out, List<String> rawNames) {
        List<OutColumn> named = new ArrayList<>(out.size());
        for (int j = 0; j < out.size(); j++) {
            if (out.get(j).sources().isEmpty()) {
                named.add(out.get(j));
                continue;
            }
            String key = nameKey(rawName(out, rawNames, j));
            List<ColumnRef> before = new ArrayList<>();
            for (int i = 0; i < j; i++) {
                if (out.get(i).sources().isEmpty()) continue;
                ColumnRef r = out.get(i).sources().get(0);
                if (nameKey(rawName(out, rawNames, i)).equals(key)) before.add(r);
            }
            named.add(before.isEmpty() ? out.get(j) : out.get(j).namedBy(before));
        }
        return named;
    }

    /** The name an output column has before it is made valid: its source's, unless given. */
    private static String rawName(List<OutColumn> out, List<String> rawNames, int j) {
        return rawNames != null ? rawNames.get(j) : out.get(j).sources().get(0).column();
    }

    private static String nameKey(String name) {
        StringBuilder sb = new StringBuilder(name.length());
        for (int k = 0; k < name.length(); k++) {
            char c = name.charAt(k);
            sb.append(BAD_SYMBOLS.indexOf(c) >= 0 ? 'x' : c);
        }
        String key = sb.toString().toUpperCase(java.util.Locale.ROOT);
        int end = key.length();
        while (end > 0 && key.charAt(end - 1) == 'X') end--;
        return key.substring(0, end);
    }
}
