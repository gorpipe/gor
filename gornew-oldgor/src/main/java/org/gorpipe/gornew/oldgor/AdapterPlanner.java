package org.gorpipe.gornew.oldgor;

import gorsat.Analysis.InferColumnTypes;
import gorsat.Commands.CommandInfo;
import gorsat.Commands.CommandParsingResult;
import gorsat.Commands.RowHeader;
import org.gorpipe.gor.model.Row;
import org.gorpipe.gor.session.GorContext;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.flow.ColumnFlowAnalyzer;
import org.gorpipe.gornew.flow.FlowColumn;
import org.gorpipe.gornew.logical.Expressions;
import org.gorpipe.gornew.logical.Limit;
import org.gorpipe.gornew.logical.LogicalPlan;
import org.gorpipe.gornew.logical.Selection;
import org.gorpipe.gornew.logical.Sort;
import org.gorpipe.gornew.physical.PhysicalPlan;
import org.gorpipe.gornew.physical.RowViewExec;

import java.util.ArrayList;
import java.util.List;
import java.util.StringJoiner;
import java.util.TreeSet;

/**
 * Plans WHERE, TOP and SORT -c to run as old gorpipe commands over row views, so the data stays
 * in batches while the old command decides which rows go on, and in what order.
 *
 * This is the first step of replacing commands one at a time: a command runs through an adapter
 * until a columnar version of it is worth writing. These three already have columnar versions,
 * which is why they come first — every answer the adapter gives can be checked against one. They
 * will be slower this way than natively; the comparison that matters is with the text bridge,
 * which turns every row of every batch into a string and back.
 *
 * The command sees only what its column flow says it reads, plus Chrom and Pos, which every old
 * row carries, and the row id — each with its type. A command that needs types, as WHERE does,
 * takes a declared type as it stands; for a column whose type is only assumed it is given the
 * type old gorpipe would infer, from the same first rows and by the same code, so a column of
 * numbers in a file without a types line is compared as numbers. A step falls back to the native
 * plan when that cannot work: its input has lost Chrom and Pos to pruning, the predicate cannot be
 * written for the old WHERE (it calls a function), or the old command's header shows it would not
 * hand the id back.
 */
public class AdapterPlanner extends BridgedQueryPlanner {

    /** The name the row id is shown under; chosen so as not to meet a real column. */
    public static final String ROW_ID = "__rowid";

    /** How many rows old gorpipe looks at to infer types, and so how many are looked at here. */
    public static final int SAMPLE_ROWS =
            Integer.parseInt(System.getProperty("gor.gorfiltering.max_rows_buffered", "10000"));

    public AdapterPlanner(GorContext gc) {
        super(gc);
    }

    @Override
    public PhysicalPlan plan(LogicalPlan logical) {
        if (logical instanceof Selection s) {
            PhysicalPlan p = viaOldCommand(s, "where", Expressions.toGorWhere(s.predicate()), true);
            return p != null ? p : super.plan(s);
        }
        if (logical instanceof Limit l) {
            PhysicalPlan p = viaOldCommand(l, "top", Long.toString(l.n()), true);
            return p != null ? p : super.plan(l);
        }
        if (logical instanceof Sort s && !s.cols().isEmpty()) {
            PhysicalPlan p = viaOldCommand(s, "sort", sortArgs(s), false);
            return p != null ? p : super.plan(s);
        }
        return super.plan(logical);
    }

    /** The step as the old command over row views, or null where that cannot work. */
    private PhysicalPlan viaOldCommand(LogicalPlan node, String command, String args, boolean filter) {
        if (args == null) return null;
        Schema in = node.children().get(0).schema();
        if (!genomic(in)) return null;

        org.gorpipe.gornew.flow.PlanFlow flow = ColumnFlowAnalyzer.analyze(node);
        List<FlowColumn> typedIn = flow.typedIn(node, 0);
        List<String> used = flow.of(node).inputs().get(0).used();
        TreeSet<Integer> picked = new TreeSet<>(List.of(0, 1));
        for (String u : used) {
            int i = in.indexOf(u);
            if (i > 1) picked.add(i);
        }
        int[] shown = picked.stream().mapToInt(Integer::intValue).toArray();
        String[] names = new String[shown.length + 1];
        String[] declaredTypes = new String[shown.length + 1];
        for (int i = 0; i < shown.length; i++) {
            names[i] = in.field(shown[i]).name();
            declaredTypes[i] = OldAnalysisAdapter.typeCode(in.field(shown[i]).type());
        }
        names[shown.length] = ROW_ID;
        declaredTypes[shown.length] = "L";
        // Shown columns whose type is only assumed, by their position in the view.
        List<Integer> assumedList = new ArrayList<>();
        for (int i = 2; i < shown.length; i++) if (!typedIn.get(shown[i]).declared()) assumedList.add(i);
        int[] assumed = assumedList.stream().mapToInt(Integer::intValue).toArray();
        String header = String.join("\t", names);

        String[] argsArr = CommandRegistryAdapter.splitArgs(args);
        CommandInfo info = CommandRegistryAdapter.lookup(command);
        CommandParsingResult probe = info.init(gorContext(), false, header, args, argsArr, null);
        // The id has to come back, and nothing else may change: the old command must hand on the
        // very columns it was shown.
        if (probe == null || probe.step() == null) return null;
        boolean needsTypes;
        try {
            if (!header.equals(probe.header())) return null;
            needsTypes = probe.step().isTypeInformationNeeded() && assumed.length > 0;
        } finally {
            CommandRegistryAdapter.discard(probe.step());
        }
        int sampleRows = needsTypes ? SAMPLE_ROWS : 0;

        PhysicalPlan child = plan(node.children().get(0));
        return new RowViewExec(child, shown, command + " " + args, header,
                (List<Row> sample) -> {
                    String[] types = needsTypes && !sample.isEmpty()
                            ? inferred(names, declaredTypes, assumed, sample) : declaredTypes;
                    return new AnalysisRowStep(info.init(gorContext(), false, header, args, argsArr, null).step(),
                            new RowHeader(names, types));
                },
                sampleRows, filter);
    }

    /**
     * The types old gorpipe would give the assumed columns, keeping the declared ones.
     *
     * Old gorpipe works these out by buffering the first rows ahead of any command that needs
     * types; the same code is run here over views of the same rows.
     */
    private static String[] inferred(String[] names, String[] declaredTypes, int[] assumed, List<Row> sample) {
        InferColumnTypes infer = new InferColumnTypes();
        infer.setRowHeader(new RowHeader(names, declaredTypes));
        infer.colsToSet_$eq(assumed);
        Row[] rows = sample.toArray(new Row[0]);
        infer.analyzeColumnTypes(rows, rows.length);
        return infer.columnTypes() == null ? declaredTypes : infer.columnTypes();
    }

    /** Chrom and Pos where an old row expects them: first, and Pos a whole number. */
    private static boolean genomic(Schema in) {
        return in.genomicOrdered() && in.size() >= 2
                && (in.field(1).type() == DataType.INT || in.field(1).type() == DataType.LONG);
    }

    /** The SORT as old gorpipe writes it: its bin, then -c with each column's order and kind. */
    private static String sortArgs(Sort s) {
        String bin = switch (s.mode()) {
            case GENOME -> "genome";
            case CHROM -> "chrom";
            default -> Integer.toString(s.window());
        };
        StringJoiner cols = new StringJoiner(",");
        for (var c : s.cols()) {
            String suffix;
            if (c.reverse() && c.numeric()) suffix = ":rn";
            else if (c.reverse()) suffix = ":r";
            else if (c.numeric()) suffix = ":n";
            else suffix = "";
            cols.add(c.name() + suffix);
        }
        return bin + " -c " + cols;
    }
}
