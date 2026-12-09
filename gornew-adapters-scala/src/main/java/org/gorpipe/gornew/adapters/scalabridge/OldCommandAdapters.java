package org.gorpipe.gornew.adapters.scalabridge;

import gorsat.Commands.CommandInfo;
import gorsat.Commands.CommandParseUtilities;
import org.gorpipe.gornew.logical.OldHeader;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * What old gorpipe commands do with columns, beyond the header they give.
 *
 * The command itself still runs on old gorpipe unchanged; this only says, for the header it was
 * described with, which input column each output column copies unchanged and which input columns
 * it reads, so that pruning and typing can go through it instead of stopping there (see
 * {@code OldHeader}). A command nothing here recognises is left to the generic adapter: every
 * column read, nothing known of its output.
 *
 * Described by what the commands have in common, most general first:
 * <ul>
 *   <li>column subsets and reorderings (HIDE, TRYHIDE, SELECT, TRYSELECT, COLUMNREORDER,
 *   COLUMNSORT): some or all of the input's columns, unchanged; nothing read;</li>
 *   <li>row filters on one expression (WHERE, TRYWHERE, UNTIL, THROWIF): every column unchanged;
 *   reads what the expression names;</li>
 *   <li>rows skipped, cut off or counted (SKIP, TOP, ROWNUM): every column unchanged, ROWNUM
 *   appending the count; nothing read but what ROWNUM groups by;</li>
 *   <li>appended computed columns (CALC, and CALCIFMISSING when a column is missing): every input
 *   column, then new ones computed from expressions; reads what the expressions name;</li>
 *   <li>columns appended from columns options name (RANK, GRANNO, COLSPLIT, MAP, MULTIMAP,
 *   INSET): every input column, then new ones; reads the column ranked, split or looked up
 *   by and those the options group by or aggregate;</li>
 *   <li>rows made many from their own values (SPLIT): the split columns made anew, the rest
 *   copied; reads the split columns;</li>
 *   <li>and per command where nothing is shared: REPLACE, which makes new values for the columns
 *   it names, reading those and what its expression names.</li>
 * </ul>
 *
 * A description has to be right, not just plausible: a column it says is not read may be dropped
 * before the command, which then sees an empty cell. So what is read comes from the command's
 * own arguments, parsed the way the command parses them, and anything that does not fit the
 * family's shape — an output column that is not an input column, say — is left to the generic
 * adapter.
 *
 * A column a command makes is of a type gornew does not know — old gorpipe works it out from the
 * expression — so it is text, and unknown to the column flow.
 */
public final class OldCommandAdapters {

    private OldCommandAdapters() {
    }

    /**
     * For each output column the input column it copies (or null), what is read (null: any), and
     * what happens to rows.
     */
    public record Description(List<String> from, List<String> reads, OldHeader.Rows rows) {
        public Description(List<String> from, List<String> reads) {
            this(from, reads, OldHeader.Rows.UNKNOWN);
        }
    }

    /**
     * What {@code command} does with columns, given the input header {@code in} and the header
     * {@code out} old gorpipe answered, or empty if that is not known here.
     *
     * @param given the header old gorpipe was handed, which for NOR input starts with the two
     *              placeholder columns old gorpipe adds
     */
    public static Optional<Description> describe(String command, List<String> in, List<String> out,
                                                 String args, List<String> given, boolean nor) {
        String lowered = command.toLowerCase(Locale.ROOT);
        switch (lowered) {
            case "hide", "tryhide", "select", "tryselect", "columnreorder", "columnsort":
                return subset(in, out, nor);

            case "where", "trywhere", "until", "throwif":
                if (!out.equals(in)) return Optional.empty();
                return Optional.of(new Description(copies(in), expressionReads(args, in), OldHeader.Rows.FILTERED));

            case "skip", "top", "first":
                if (!out.equals(in)) return Optional.empty();
                return Optional.of(new Description(copies(in), new ArrayList<>(), OldHeader.Rows.FILTERED));

            case "rownum": {
                if (!(out.size() == in.size() + 1 && startsWith(out, in))) return Optional.empty();
                Set<String> grouped = new HashSet<>();
                for (int k : ints(CommandParseUtilities.columnsOfOptionWithNil(
                        CommandRegistryAdapter.splitArgs(args), "-gc", String.join("\t", given), nor, false))) {
                    grouped.add(given.get(k));
                }
                List<String> reads = new ArrayList<>();
                for (String n : in) if (grouped.contains(n)) reads.add(n);
                List<String> from = new ArrayList<>(in);
                from.add(null);
                return Optional.of(new Description(from, reads, OldHeader.Rows.PRESERVED));
            }

            case "calcifmissing", "calc":
                if (!startsWith(out, in)) return Optional.empty();
                return Optional.of(new Description(withMade(in, out.size()), expressionReads(args, in),
                        OldHeader.Rows.PRESERVED));

            case "replace": {
                if (!(out.equals(in) && args.trim().indexOf(' ') > 0)) return Optional.empty();
                String trimmed = args.trim();
                int sp = trimmed.indexOf(' ');
                Set<String> targets = new HashSet<>();
                for (int k : ints(CommandParseUtilities.columnsFromHeader(trimmed.substring(0, sp),
                        String.join("\t", given), nor, false))) {
                    targets.add(given.get(k));
                }
                List<String> reads = expressionReads(trimmed.substring(sp + 1), in);
                List<String> readsAll = null;
                if (reads != null) {
                    readsAll = new ArrayList<>();
                    for (String n : in) if (reads.contains(n) || targets.contains(n)) readsAll.add(n);
                }
                List<String> from = new ArrayList<>(in.size());
                for (String n : in) from.add(targets.contains(n) ? null : n);
                return Optional.of(new Description(from, readsAll, OldHeader.Rows.PRESERVED));
            }

            // Each row with columns of its own added, from the column ranked and those grouped by.
            // A bin's rows go on in the order they came when the bin closes; -rmax drops some.
            case "rank": {
                if (!(out.size() > in.size() && startsWith(out, in))) return Optional.empty();
                OldHeader.Rows rows = hasOption(args, "-rmax") ? OldHeader.Rows.UNKNOWN : OldHeader.Rows.PRESERVED;
                return optionReads("rank", args, given, nor, List.of("-gc"), nor ? 0 : 1)
                        .map(reads -> new Description(withMade(in, out.size()), inOrder(in, reads), rows));
            }

            // Each row with its bin's aggregates added, from the columns aggregated and grouped by.
            // A bin's rows go on in the order they came when the bin closes; with -range, rows go
            // on as a window around each passes, which is not claimed.
            case "granno": {
                if (!(out.size() > in.size() && startsWith(out, in))) return Optional.empty();
                OldHeader.Rows rows = hasOption(args, "-range") ? OldHeader.Rows.UNKNOWN : OldHeader.Rows.PRESERVED;
                return optionReads("granno", args, given, nor, List.of("-gc", "-ac", "-sc", "-ic", "-fc"), null)
                        .map(reads -> new Description(withMade(in, out.size()), inOrder(in, reads), rows));
            }

            // Each row with the parts of one column added, read from that column.
            case "colsplit":
                if (!(out.size() > in.size() && startsWith(out, in))) return Optional.empty();
                return optionReads("colsplit", args, given, nor, List.of(), 0)
                        .map(reads -> new Description(withMade(in, out.size()), inOrder(in, reads),
                                OldHeader.Rows.PRESERVED));

            // Rows looked up by their -c columns in a file. INSET without -b keeps the rows found
            // (or, with -not, those not); with -b it marks each. MAP with -m keeps every row, one
            // each, filling what was not found; without -m, -not, -l, -cartesian or -ordered (and
            // MULTIMAP) a row can be dropped or made many, which is not claimed.
            case "map", "multimap", "inset": {
                if (!startsWith(out, in)) return Optional.empty();
                String[] split = CommandRegistryAdapter.splitArgs(args);
                OldHeader.Rows rows;
                if (has(split, "-ordered") || has(split, "-cartesian")) {
                    rows = OldHeader.Rows.UNKNOWN;
                } else if (lowered.equals("inset")) {
                    if (out.size() == in.size() && !has(split, "-b")) rows = OldHeader.Rows.FILTERED;
                    else if (out.size() > in.size() && has(split, "-b")) rows = OldHeader.Rows.PRESERVED;
                    else rows = OldHeader.Rows.UNKNOWN;
                } else if (lowered.equals("map") && has(split, "-m") && !has(split, "-not") && !has(split, "-l")) {
                    rows = OldHeader.Rows.PRESERVED;
                } else {
                    rows = OldHeader.Rows.UNKNOWN;
                }
                return optionReads(lowered, args, given, nor, List.of("-c"), null)
                        .map(reads -> new Description(withMade(in, out.size()), inOrder(in, reads), rows));
            }

            // Each row once for each value in its split columns, which take those values; the rest
            // of the row is copied.
            case "split":
                if (!out.equals(in)) return Optional.empty();
                return optionReads("split", args, given, nor, List.of(), 0).map(reads -> {
                    List<String> from = new ArrayList<>(in.size());
                    for (String n : in) from.add(reads.contains(n) ? null : n);
                    return new Description(from, inOrder(in, reads));
                });

            default:
                return Optional.empty();
        }
    }

    /**
     * The columns a command's options and one of its positional arguments name, parsed as the
     * command parses them, or empty if they cannot be: then nothing is claimed.
     *
     * @param positional the positional argument naming columns, or null for none
     */
    private static Optional<Set<String>> optionReads(String command, String args, List<String> given,
                                                     boolean nor, List<String> options, Integer positional) {
        try {
            CommandInfo info = CommandRegistryAdapter.lookup(command);
            String[] split = CommandRegistryAdapter.splitArgs(args);
            // The positional arguments, checked as the command checks them; options are read from
            // the arguments as given, as the command reads them.
            String[] iargs = CommandParseUtilities.validateCommandArguments(split, info.commandArguments())._1();
            String header = String.join("\t", given);
            List<Integer> at = new ArrayList<>();
            for (String o : options) {
                at.addAll(ints(CommandParseUtilities.columnsOfOptionWithNil(split, o, header, nor, false)));
            }
            if (positional != null) {
                at.addAll(ints(CommandParseUtilities.columnsFromHeader(iargs[positional], header, nor, false)));
            }
            Set<String> out = new HashSet<>();
            for (int k : at) out.add(given.get(k));
            return Optional.of(out);
        } catch (Exception notParsed) {
            return Optional.empty();
        }
    }

    /** Old gorpipe's list of column positions, as Java's. */
    private static List<Integer> ints(scala.collection.immutable.List<Object> positions) {
        List<Integer> out = new ArrayList<>(positions.size());
        for (Object p : scala.jdk.javaapi.CollectionConverters.asJava(positions)) out.add((Integer) p);
        return out;
    }

    private static boolean has(String[] split, String option) {
        return CommandParseUtilities.hasOption(split, option);
    }

    private static boolean hasOption(String args, String option) {
        return CommandParseUtilities.hasOption(CommandRegistryAdapter.splitArgs(args), option);
    }

    /** Whether {@code out} begins with every column of {@code in}, in order. */
    private static boolean startsWith(List<String> out, List<String> in) {
        return out.size() >= in.size() && out.subList(0, in.size()).equals(in);
    }

    /** The input's columns, then one made column for each of the rest of {@code outSize}. */
    private static List<String> withMade(List<String> in, int outSize) {
        List<String> out = new ArrayList<>(in);
        out.addAll(Collections.nCopies(Math.max(0, outSize - in.size()), null));
        return out;
    }

    private static List<String> inOrder(List<String> in, Set<String> reads) {
        List<String> out = new ArrayList<>();
        for (String n : in) if (reads.contains(n)) out.add(n);
        return out;
    }

    /**
     * Some of the input's columns, unchanged, in some order, read by nothing.
     *
     * Only when every output column is an input column by name, and names are not repeated, so
     * the name says which column it is; and for genomic rows only when the position stays in
     * front — moving other columns before it renames Chrom and Pos instead (COLUMNREORDER,
     * COLUMNSORT).
     */
    private static Optional<Description> subset(List<String> in, List<String> out, boolean nor) {
        Set<String> inUpper = new HashSet<>();
        for (String n : in) inUpper.add(n.toUpperCase());
        Set<String> outUpper = new HashSet<>();
        for (String n : out) outUpper.add(n.toUpperCase());
        boolean positionKept = nor || (out.size() >= 2 && in.size() >= 2 && out.subList(0, 2).equals(in.subList(0, 2)));
        if (inUpper.size() != in.size() || outUpper.size() != out.size() || !in.containsAll(out) || !positionKept) {
            return Optional.empty();
        }
        return Optional.of(new Description(copies(out), new ArrayList<>(), OldHeader.Rows.PRESERVED));
    }

    private static List<String> copies(List<String> names) {
        return new ArrayList<>(names);
    }

    /**
     * The input columns an old gorpipe expression reads, in the input's order, or null if that
     * cannot be told from its text.
     *
     * An expression names the columns it reads, so any input column whose name occurs anywhere in
     * its text, ignoring case, is taken as read. That claims too much — a column named A is "read"
     * by any expression with an a in it — which only costs an optimization, where splitting the
     * text into words would miss names that are not words: 1000G_AF, gnomAD.AF. An expression can
     * also reach columns without naming them: by number ({@code #3}, {@code $3}), the whole row
     * ({@code #rc}), or a list of names or patterns (COLS2LIST). An expression that does any of
     * that may read anything.
     */
    public static List<String> expressionReads(String expression, List<String> in) {
        String upper = expression.toUpperCase();
        if (expression.contains("#") || expression.contains("$") || upper.contains("COLS2LIST")) return null;
        List<String> out = new ArrayList<>();
        for (String n : in) if (upper.contains(n.toUpperCase())) out.add(n);
        return out;
    }
}
