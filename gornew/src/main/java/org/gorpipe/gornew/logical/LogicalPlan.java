package org.gorpipe.gornew.logical;

import org.gorpipe.gornew.api.Schema;

import java.util.List;

public sealed interface LogicalPlan permits Scan, Selection, Projection, Limit, Calc, Replace, GroupWindow, Merge, Write, Sort, Join, LeftJoin, VarJoin, SegJoin, AtExtrema, ThrowIf, MapLookup, InSet, Split, RowNumber, Granno, Distinct, CsvSel, OldCommand {
    Schema schema();

    List<LogicalPlan> children();

    /**
     * What this step does with columns: for each input, which columns it reads and which of those
     * as numbers; for its output, where each column comes from; and what it does to rows. The
     * column flow (pruning, type inference, identity) is built from these.
     *
     * Every native step answers for itself, so a new kind of step cannot be added without saying
     * what it reads. An old gorpipe command answers through its adapter.
     *
     * @param inputs the schema arriving on each input, in {@link #children()} order
     */
    org.gorpipe.gornew.flow.StepFlow flow(List<org.gorpipe.gornew.api.Schema> inputs);

    default void explain(StringBuilder sb, int indent) {
        sb.append("  ".repeat(indent)).append(this).append('\n');
        for (LogicalPlan child : children()) {
            child.explain(sb, indent + 1);
        }
    }

    default String explainTree() {
        StringBuilder sb = new StringBuilder();
        explain(sb, 0);
        return sb.toString();
    }
}
