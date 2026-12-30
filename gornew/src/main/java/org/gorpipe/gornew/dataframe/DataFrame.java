package org.gorpipe.gornew.dataframe;

import org.gorpipe.gornew.api.DataSource;
import org.gorpipe.gornew.logical.BinaryExpr;
import org.gorpipe.gornew.logical.BinaryOp;
import org.gorpipe.gornew.logical.Column;
import org.gorpipe.gornew.logical.Limit;
import org.gorpipe.gornew.logical.Literal;
import org.gorpipe.gornew.logical.LogicalExpr;
import org.gorpipe.gornew.logical.LogicalPlan;
import org.gorpipe.gornew.logical.Projection;
import org.gorpipe.gornew.logical.Scan;
import org.gorpipe.gornew.logical.Selection;

import java.util.List;

public final class DataFrame {
    private final LogicalPlan plan;

    private DataFrame(LogicalPlan plan) {
        this.plan = plan;
    }

    public static DataFrame scan(String path, DataSource source) {
        return new DataFrame(new Scan(path, source));
    }

    public LogicalPlan plan() {
        return plan;
    }

    public DataFrame filter(LogicalExpr predicate) {
        return new DataFrame(new Selection(plan, predicate));
    }

    public DataFrame limit(long n) {
        return new DataFrame(new Limit(plan, n));
    }

    public DataFrame select(String... cols) {
        return new DataFrame(new Projection(plan, List.of(cols)));
    }

    public static LogicalExpr col(String name) {
        return new Column(name);
    }

    public static LogicalExpr lit(String s) {
        return Literal.ofString(s);
    }

    public static LogicalExpr lit(long v) {
        return Literal.ofLong(v);
    }

    public static LogicalExpr eq(LogicalExpr l, LogicalExpr r) {
        return new BinaryExpr(l, BinaryOp.EQ, r);
    }

    public static LogicalExpr lt(LogicalExpr l, LogicalExpr r) {
        return new BinaryExpr(l, BinaryOp.LT, r);
    }

    public static LogicalExpr and(LogicalExpr l, LogicalExpr r) {
        return new BinaryExpr(l, BinaryOp.AND, r);
    }

    public static LogicalExpr or(LogicalExpr l, LogicalExpr r) {
        return new BinaryExpr(l, BinaryOp.OR, r);
    }
}
