package org.gorpipe.gornew.optimizer;

import org.gorpipe.gornew.api.SupportsFilterPushdown;
import org.gorpipe.gornew.logical.BinaryExpr;
import org.gorpipe.gornew.logical.Column;
import org.gorpipe.gornew.logical.Limit;
import org.gorpipe.gornew.logical.Literal;
import org.gorpipe.gornew.logical.LogicalExpr;
import org.gorpipe.gornew.logical.LogicalPlan;
import org.gorpipe.gornew.logical.Projection;
import org.gorpipe.gornew.logical.Scan;
import org.gorpipe.gornew.logical.Selection;

public final class PredicatePushdownRule implements OptimizerRule {

    @Override
    public String name() {
        return "PredicatePushdown";
    }

    @Override
    public LogicalPlan apply(LogicalPlan plan) {
        return rewrite(plan);
    }

    private LogicalPlan rewrite(LogicalPlan plan) {
        if (plan instanceof Selection sel) {
            LogicalPlan rewrittenInput = rewrite(sel.input());
            if (rewrittenInput instanceof Scan scan && scan.source() instanceof SupportsFilterPushdown sfp) {
                String gorWhere = toGorWhere(sel.predicate());
                if (gorWhere != null && sfp.pushFilter(gorWhere)) {
                    return scan.withPushedFilter(gorWhere);
                }
            }
            return rewrittenInput == sel.input() ? sel : new Selection(rewrittenInput, sel.predicate());
        }
        if (plan instanceof Projection p) {
            LogicalPlan input = rewrite(p.input());
            return input == p.input() ? p : new Projection(input, p.columns());
        }
        if (plan instanceof Limit l) {
            LogicalPlan input = rewrite(l.input());
            return input == l.input() ? l : new Limit(input, l.n());
        }
        return plan;
    }

    static String toGorWhere(LogicalExpr e) {
        if (e instanceof Column c) return c.name();
        if (e instanceof Literal l) {
            return l.type() == org.gorpipe.gornew.api.DataType.STRING
                    ? "'" + l.value() + "'"
                    : String.valueOf(l.value());
        }
        if (e instanceof BinaryExpr b) {
            String left = toGorWhere(b.left());
            String right = toGorWhere(b.right());
            if (left == null || right == null) return null;
            return "(" + left + " " + b.op().symbol() + " " + right + ")";
        }
        return null;
    }
}
