package org.gorpipe.gornew.logical;

import org.gorpipe.gornew.api.Field;
import org.gorpipe.gornew.api.Schema;

import java.util.ArrayList;
import java.util.List;

/**
 * Tiny visitor that walks the logical plan tree and replaces a target node with a replacement,
 * returning a new tree. Records are immutable so untouched subtrees are reused by reference.
 */
public final class LogicalPlanRewriter {

    private LogicalPlanRewriter() {}

    /**
     * Computes output schema for snpsnp-style joins: left cols + right cols[2..] (Chrom/Pos of right excluded).
     * // if right has no data columns beyond Chrom/Pos, loop is a no-op and output equals left schema
     */
    static Schema joinSchema(Schema left, Schema right) {
        List<Field> fields = new ArrayList<>(left.fields());
        for (int i = 2; i < right.size(); i++) fields.add(right.field(i));
        return new Schema(fields, true);
    }

    public static LogicalPlan replace(LogicalPlan plan, LogicalPlan target, LogicalPlan replacement) {
        if (plan == target) return replacement;
        if (plan instanceof Scan) return plan;
        if (plan instanceof Selection s) {
            LogicalPlan ni = replace(s.input(), target, replacement);
            return ni == s.input() ? s : new Selection(ni, s.predicate());
        }
        if (plan instanceof Projection p) {
            LogicalPlan ni = replace(p.input(), target, replacement);
            return ni == p.input() ? p : new Projection(ni, p.columns());
        }
        if (plan instanceof Limit l) {
            LogicalPlan ni = replace(l.input(), target, replacement);
            return ni == l.input() ? l : new Limit(ni, l.n());
        }
        if (plan instanceof Calc c) {
            LogicalPlan ni = replace(c.input(), target, replacement);
            return ni == c.input() ? c : new Calc(ni, c.columnName(), c.expr());
        }
        if (plan instanceof GroupWindow g) {
            LogicalPlan ni = replace(g.input(), target, replacement);
            return ni == g.input() ? g : new GroupWindow(ni, g.mode(), g.binSize(), g.aggs());
        }
        if (plan instanceof Merge m) {
            LogicalPlan nl = replace(m.left(), target, replacement);
            LogicalPlan nr = replace(m.right(), target, replacement);
            return (nl == m.left() && nr == m.right()) ? m : new Merge(nl, nr);
        }
        if (plan instanceof Write w) {
            LogicalPlan ni = replace(w.input(), target, replacement);
            return ni == w.input() ? w : new Write(ni, w.path());
        }
        if (plan instanceof Sort s) {
            LogicalPlan ni = replace(s.input(), target, replacement);
            return ni == s.input() ? s : new Sort(ni);
        }
        if (plan instanceof Join j) {
            LogicalPlan nl = replace(j.left(), target, replacement);
            LogicalPlan nr = replace(j.right(), target, replacement);
            return (nl == j.left() && nr == j.right()) ? j : new Join(nl, nr, j.emptyValue());
        }
        if (plan instanceof LeftJoin lj) {
            LogicalPlan nl = replace(lj.left(), target, replacement);
            LogicalPlan nr = replace(lj.right(), target, replacement);
            return (nl == lj.left() && nr == lj.right()) ? lj : new LeftJoin(nl, nr, lj.emptyValue());
        }
        if (plan instanceof VarJoin vj) {
            LogicalPlan nl = replace(vj.left(), target, replacement);
            LogicalPlan nr = replace(vj.right(), target, replacement);
            return (nl == vj.left() && nr == vj.right()) ? vj : new VarJoin(nl, nr, vj.emptyValue());
        }
        if (plan instanceof AtExtrema a) {
            LogicalPlan ni = replace(a.input(), target, replacement);
            return ni == a.input() ? a : new AtExtrema(ni, a.binSize(), a.column(), a.isMax());
        }
        if (plan instanceof OldCommand oc) {
            LogicalPlan ni = replace(oc.input(), target, replacement);
            return ni == oc.input() ? oc : new OldCommand(ni, oc.commandName(), oc.args());
        }
        return plan;
    }

    /** Locates the first Scan node in a left-deep traversal. Used by PGOR expansion. */
    public static Scan findFirstScan(LogicalPlan plan) {
        if (plan instanceof Scan s) return s;
        if (plan.children().isEmpty()) return null;
        return findFirstScan(plan.children().get(0));
    }
}
