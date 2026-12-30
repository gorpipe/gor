package org.gorpipe.gornew.optimizer;

import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.flow.ColumnFlowAnalyzer;
import org.gorpipe.gornew.logical.Join;
import org.gorpipe.gornew.logical.LogicalPlan;
import org.gorpipe.gornew.logical.LogicalPlanRewriter;
import org.gorpipe.gornew.logical.Merge;
import org.gorpipe.gornew.logical.Projection;
import org.gorpipe.gornew.logical.Scan;
import org.gorpipe.gornew.logical.Sort;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Reads, and carries, only the columns a query needs.
 *
 * What is needed comes from the column flow: worked backwards from the result, each step needs
 * from its input what it reads plus what it hands on to someone who needs it. Every source is
 * then told to deliver just that.
 *
 * The rule this replaces knew five kinds of step by name and stopped at the first other one, so
 * a SORT, MERGE or JOIN anywhere above a source meant reading every column. The flow describes
 * those as well as anything, so pruning now goes through them — as far as is safe, which the
 * flow also says: SORT without -c compares every column to break ties on position, so nothing
 * below it can be dropped.
 *
 * Pruning sources is not always enough on its own. A step between a source and a MERGE may need
 * a column the MERGE does not — a WHERE on Count, say — and hands it on regardless, so the MERGE
 * would see two inputs of different shapes. Steps that copy whole rows, MERGE, JOIN and SORT, are
 * therefore given inputs trimmed to what they need, which both matches the shapes and spares
 * them carrying columns nobody reads.
 *
 * The result must keep the columns the query asked for, in the same order. A rewrite that would
 * not is abandoned rather than run.
 */
public final class ColumnPruningRule implements OptimizerRule {

    @Override
    public String name() {
        return "ColumnPruning";
    }

    @Override
    public LogicalPlan apply(LogicalPlan plan) {
        Map<LogicalPlan, List<String>> live = ColumnFlowAnalyzer.analyze(plan).liveColumns();
        LogicalPlan pruned = rewrite(plan, live);
        if (!names(pruned.schema()).equals(names(plan.schema()))) return plan;
        return pruned;
    }

    private static LogicalPlan rewrite(LogicalPlan node, Map<LogicalPlan, List<String>> live) {
        if (node instanceof Scan s) return pruneSource(s, live.get(s));
        List<LogicalPlan> children = node.children();
        List<LogicalPlan> rewritten = new ArrayList<>(children.size());
        boolean changed = false;
        for (LogicalPlan child : children) {
            LogicalPlan r = rewrite(child, live);
            if (copiesRows(node)) r = trim(r, live.get(child));
            changed |= r != child;
            rewritten.add(r);
        }
        return changed ? LogicalPlanRewriter.withChildren(node, rewritten) : node;
    }

    /** A source asked for only what is needed of it. */
    private static Scan pruneSource(Scan s, List<String> needed) {
        Schema full = s.source().schema();
        // Every row still has to exist even if no column of it is wanted, so one is kept.
        List<String> keep = needed.isEmpty() ? List.of(full.field(0).name()) : needed;
        if (keep.size() == full.size() && s.projection().isEmpty()) return s;
        return keep.equals(s.projection()) ? s : s.withProjection(keep);
    }

    /** Steps that move whole rows, so every column they are handed costs them. */
    private static boolean copiesRows(LogicalPlan node) {
        return node instanceof Merge || node instanceof Join || node instanceof Sort;
    }

    /** An input cut down to the needed columns, if it has more. */
    private static LogicalPlan trim(LogicalPlan input, List<String> needed) {
        if (needed == null || needed.isEmpty()) return input;
        List<String> has = names(input.schema());
        return has.equals(needed) ? input : new Projection(input, needed);
    }

    private static List<String> names(Schema s) {
        List<String> n = new ArrayList<>(s.size());
        for (int i = 0; i < s.size(); i++) n.add(s.field(i).name());
        return n;
    }
}
