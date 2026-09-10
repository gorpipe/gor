package org.gorpipe.gornew.optimizer;

import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.logical.AggFn;
import org.gorpipe.gornew.logical.AggSpec;
import org.gorpipe.gornew.logical.BinaryExpr;
import org.gorpipe.gornew.logical.Calc;
import org.gorpipe.gornew.logical.Column;
import org.gorpipe.gornew.logical.FunctionCall;
import org.gorpipe.gornew.logical.GroupWindow;
import org.gorpipe.gornew.logical.Limit;
import org.gorpipe.gornew.logical.LogicalExpr;
import org.gorpipe.gornew.logical.LogicalPlan;
import org.gorpipe.gornew.logical.Projection;
import org.gorpipe.gornew.logical.Scan;
import org.gorpipe.gornew.logical.Selection;

import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

public final class ProjectionPushdownRule implements OptimizerRule {

    @Override
    public String name() {
        return "ProjectionPushdown";
    }

    /**
     * Column names are matched case-insensitively, the same way {@link Schema#indexOf} resolves
     * them. Matching case-sensitively here would prune a column the rest of the plan still reads.
     */
    private static Set<String> nameSet(Collection<String> names) {
        Set<String> s = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        s.addAll(names);
        return s;
    }

    @Override
    public LogicalPlan apply(LogicalPlan plan) {
        // Compute columns required by the root: for the user-visible plan, all output columns are required.
        Set<String> required = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (var f : plan.schema().fields()) required.add(f.name());
        return rewrite(plan, required);
    }

    private LogicalPlan rewrite(LogicalPlan plan, Set<String> required) {
        if (plan instanceof Scan s) {
            Schema full = s.source().schema();
            List<String> proj = full.fields().stream()
                    .map(org.gorpipe.gornew.api.Field::name)
                    .filter(required::contains)
                    .toList();
            if (proj.isEmpty()) {
                proj = List.of(full.fields().get(0).name());
            }
            return s.withProjection(proj);
        }
        if (plan instanceof Projection p) {
            Set<String> needed = nameSet(p.columns());
            return new Projection(rewrite(p.input(), needed), p.columns());
        }
        if (plan instanceof Selection sel) {
            Set<String> needed = nameSet(required);
            collectCols(sel.predicate(), needed);
            return new Selection(rewrite(sel.input(), needed), sel.predicate());
        }
        if (plan instanceof Calc c) {
            // The rule used to stop here, so a select above a calc pruned nothing: the scan below
            // still read every column. What the input has to supply is whatever the rest of the
            // plan needs, less the column this calc produces, plus whatever its expression reads.
            Set<String> needed = nameSet(required);
            needed.remove(c.columnName());
            collectCols(c.expr(), needed);
            return new Calc(rewrite(c.input(), needed), c.columnName(), c.expr());
        }
        if (plan instanceof Limit l) {
            return new Limit(rewrite(l.input(), required), l.n());
        }
        if (plan instanceof GroupWindow g) {
            Schema in = g.input().schema();
            Set<String> needed = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
            // Windowing requires chrom (col 0) and pos (col 1) — always.
            needed.add(in.field(0).name());
            needed.add(in.field(1).name());
            for (AggSpec a : g.aggs()) {
                if (a.sourceCol() != null) needed.add(a.sourceCol());
            }
            // The -gc columns are read to build the group key, so they cannot be pruned either.
            needed.addAll(g.groupCols());
            // -cdist counts distinct whole rows, so pruning any column would merge rows that
            // differ only in what was pruned and undercount them.
            for (AggSpec a : g.aggs()) {
                if (a.fn() == AggFn.CDIST) {
                    for (var f : in.fields()) needed.add(f.name());
                }
            }
            return new GroupWindow(rewrite(g.input(), needed), g.mode(), g.binSize(), g.aggs(),
                    g.groupCols(), g.setLen(), g.sep());
        }
        return plan;
    }

    /**
     * Collects every column an expression reads, including the ones that only appear as function
     * arguments — {@code where len(Ref) = 1} needs Ref just as much as {@code where Ref = 'A'}.
     */
    private static void collectCols(LogicalExpr e, Set<String> into) {
        if (e instanceof Column c) into.add(c.name());
        else if (e instanceof BinaryExpr b) {
            collectCols(b.left(), into);
            collectCols(b.right(), into);
        } else if (e instanceof FunctionCall fc) {
            for (LogicalExpr a : fc.args()) collectCols(a, into);
        }
    }
}
