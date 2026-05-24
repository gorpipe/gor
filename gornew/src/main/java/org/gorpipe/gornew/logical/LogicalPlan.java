package org.gorpipe.gornew.logical;

import org.gorpipe.gornew.api.Schema;

import java.util.List;

public sealed interface LogicalPlan permits Scan, Selection, Projection, Limit, Calc, GroupWindow, Merge, Write, Sort, Join, LeftJoin, VarJoin, AtExtrema, OldCommand {
    Schema schema();

    List<LogicalPlan> children();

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
