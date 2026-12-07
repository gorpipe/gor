package org.gorpipe.gornew.planner;

import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.functions.FunctionRegistry;
import org.gorpipe.gornew.functions.GorFunction;
import org.gorpipe.gornew.logical.AggSpec;
import org.gorpipe.gornew.logical.BinaryExpr;
import org.gorpipe.gornew.logical.BinaryOp;
import org.gorpipe.gornew.logical.Calc;
import org.gorpipe.gornew.logical.Column;
import org.gorpipe.gornew.logical.FunctionCall;
import org.gorpipe.gornew.logical.GroupWindow;
import org.gorpipe.gornew.logical.Limit;
import org.gorpipe.gornew.logical.Literal;
import org.gorpipe.gornew.logical.LogicalExpr;
import org.gorpipe.gornew.logical.LogicalPlan;
import org.gorpipe.gornew.logical.Join;
import org.gorpipe.gornew.logical.LeftJoin;
import org.gorpipe.gornew.logical.Merge;
import org.gorpipe.gornew.logical.AtExtrema;
import org.gorpipe.gornew.logical.VarJoin;
import org.gorpipe.gornew.logical.Projection;
import org.gorpipe.gornew.logical.Scan;
import org.gorpipe.gornew.logical.Selection;
import org.gorpipe.gornew.logical.Sort;
import org.gorpipe.gornew.logical.OldCommand;
import org.gorpipe.gornew.logical.Write;
import org.gorpipe.gornew.physical.CalcExec;
import org.gorpipe.gornew.physical.GroupWindowExec;
import org.gorpipe.gornew.physical.LimitExec;
import org.gorpipe.gornew.physical.JoinExec;
import org.gorpipe.gornew.physical.MergeExec;
import org.gorpipe.gornew.physical.AtExtremaExec;
import org.gorpipe.gornew.physical.VarJoinExec;
import org.gorpipe.gornew.physical.PhysicalExpr;
import org.gorpipe.gornew.physical.PhysicalPlan;
import org.gorpipe.gornew.physical.ProjectionExec;
import org.gorpipe.gornew.physical.ScanExec;
import org.gorpipe.gornew.physical.SelectionExec;
import org.gorpipe.gornew.physical.SortExec;
import org.gorpipe.gornew.physical.WriteExec;
import org.gorpipe.gornew.physical.expr.AndExpr;
import org.gorpipe.gornew.physical.expr.ArithExpr;
import org.gorpipe.gornew.physical.expr.ColumnExpr;
import org.gorpipe.gornew.physical.expr.CompareExpr;
import org.gorpipe.gornew.physical.expr.FunctionCallExpr;
import org.gorpipe.gornew.physical.expr.LiteralExpr;
import org.gorpipe.gornew.physical.expr.OrExpr;

import java.util.ArrayList;
import java.util.List;

public class QueryPlanner {

    public PhysicalPlan plan(LogicalPlan logical) {
        // Trigger type resolution for validation.
        logical.schema();

        if (logical instanceof Scan s) {
            return new ScanExec(s.source(), s.projection(), s.schema());
        }
        if (logical instanceof Selection sel) {
            PhysicalPlan child = plan(sel.input());
            PhysicalExpr pe = compileExpr(sel.predicate(), sel.input().schema());
            return new SelectionExec(child, pe);
        }
        if (logical instanceof Projection p) {
            PhysicalPlan child = plan(p.input());
            Schema in = p.input().schema();
            int[] idx = new int[p.columns().size()];
            for (int i = 0; i < idx.length; i++) {
                idx[i] = in.indexOf(p.columns().get(i));
            }
            return new ProjectionExec(child, idx, p.schema());
        }
        if (logical instanceof Limit l) {
            return new LimitExec(plan(l.input()), l.n());
        }
        if (logical instanceof Calc c) {
            PhysicalPlan child = plan(c.input());
            PhysicalExpr pe = compileExpr(c.expr(), c.input().schema());
            return new CalcExec(child, pe, c.schema());
        }
        if (logical instanceof GroupWindow g) {
            PhysicalPlan child = plan(g.input());
            Schema in = g.input().schema();
            int[] srcIdx = new int[g.aggs().size()];
            for (int i = 0; i < srcIdx.length; i++) {
                AggSpec a = g.aggs().get(i);
                srcIdx[i] = a.sourceCol() == null ? -1 : in.indexOf(a.sourceCol());
            }
            int[] gcIdx = new int[g.groupCols().size()];
            for (int i = 0; i < gcIdx.length; i++) {
                gcIdx[i] = in.indexOf(g.groupCols().get(i));
                if (gcIdx[i] < 0) {
                    throw new IllegalArgumentException("Unknown grouping column '" + g.groupCols().get(i) + "'");
                }
            }
            return new GroupWindowExec(child, g.mode(), g.binSize(), g.aggs(), srcIdx, g.schema(),
                    gcIdx, g.isBinned(), g.setLen(), g.sep());
        }
        if (logical instanceof Merge m) {
            Schema out = m.schema();
            Schema ls = m.left().schema();
            Schema rs = m.right().schema();
            String empty = m.emptyValue().isEmpty() ? null : m.emptyValue();
            PhysicalPlan left = aligned(plan(m.left()), m.leftLayout(), ls, out,
                    fills(out.size(), empty, m.sourceColumn(), "L"));
            PhysicalPlan right = aligned(plan(m.right()), m.rightLayout(), rs, out,
                    fills(out.size(), empty, m.sourceColumn(), "R"));
            int n = m.tieCols().size();
            int[] tieCols = new int[n];
            boolean[] reverse = new boolean[n];
            boolean[] number = new boolean[n];
            for (int i = 0; i < n; i++) {
                tieCols[i] = out.indexOf(m.tieCols().get(i).name());
                reverse[i] = m.tieCols().get(i).reverse();
                number[i] = m.tieCols().get(i).numeric();
            }
            return new MergeExec(left, right, out, tieCols, reverse, number);
        }
        if (logical instanceof Join j) {
            PhysicalPlan left = plan(j.left());
            PhysicalPlan right = plan(j.right());
            return new JoinExec(left, right, j.schema(), false, j.emptyValue());
        }
        if (logical instanceof LeftJoin lj) {
            PhysicalPlan left = plan(lj.left());
            PhysicalPlan right = plan(lj.right());
            return new JoinExec(left, right, lj.schema(), true, lj.emptyValue());
        }
        if (logical instanceof org.gorpipe.gornew.logical.SegJoin sj) {
            PhysicalPlan left = plan(sj.left());
            PhysicalPlan right = plan(sj.right());
            return new org.gorpipe.gornew.physical.SegJoinExec(left, right, sj.schema(), sj.options(),
                    sj.rightOutput(sj.right().schema()));
        }
        if (logical instanceof VarJoin vj) {
            PhysicalPlan left = plan(vj.left());
            PhysicalPlan right = plan(vj.right());
            return new VarJoinExec(left, right, vj.schema(), vj.options(),
                    vj.rightOutput(vj.right().schema()));
        }
        if (logical instanceof AtExtrema a) {
            PhysicalPlan ch = plan(a.input());
            Schema in = a.input().schema();
            int col = in.indexOf(a.column());
            if (col < 0) throw new IllegalArgumentException("ATMAX/ATMIN: column not found: " + a.column());
            int[] groups = new int[a.groupCols().size()];
            for (int i = 0; i < groups.length; i++) groups[i] = in.indexOf(a.groupCols().get(i));
            int bins = a.mode() == org.gorpipe.gornew.logical.BinMode.NUMERIC ? a.binSize() : 0;
            return new AtExtremaExec(ch, bins, a.mode() == org.gorpipe.gornew.logical.BinMode.GENOME,
                    col, a.isMax(), a.last(), a.asText(), groups, a.schema());
        }
        if (logical instanceof Write w) {
            return new WriteExec(plan(w.input()), w.path());
        }
        if (logical instanceof Sort s) {
            return new SortExec(plan(s.input()), s.schema(), SortExec.defaultSpillThreshold(),
                    s.window(), s.cols());
        }
        if (logical instanceof OldCommand oc && oc.header() != null && oc.header().headerOnly()) {
            return renamed(plan(oc.input()), oc.schema());
        }
        if (logical instanceof OldCommand oc) {
            throw new IllegalStateException(
                "Command '" + oc.commandName() + "' is not natively implemented. " +
                "Use BridgedQueryPlanner from gornew-adapters-scala for old-command support.");
        }
        throw new IllegalStateException("Unknown plan node: " + logical);
    }

    /**
     * A side of a MERGE laid out to the merged schema, unless it already is: a column it lacks
     * is {@code fill}'s value there, or empty.
     */
    private static PhysicalPlan aligned(PhysicalPlan side, int[] at, Schema own, Schema out, String[] fill) {
        boolean same = own.size() == out.size();
        for (int j = 0; same && j < at.length; j++) same = at[j] == j;
        return same ? side : new org.gorpipe.gornew.physical.AlignExec(side, at, out, fill);
    }

    /** What a MERGE side holds in the columns it lacks: {@code empty}, and its name as Source. */
    private static String[] fills(int n, String empty, int source, String side) {
        String[] fill = new String[n];
        java.util.Arrays.fill(fill, empty);
        if (source >= 0) fill[source] = side;
        return fill;
    }

    /**
     * The input's batches under new column names — what a command that only renames columns,
     * RENAME or PREFIX, does. The columns themselves are handed on as they are.
     */

    public static PhysicalPlan renamed(PhysicalPlan input, Schema out) {
        int[] same = new int[out.size()];
        for (int i = 0; i < same.length; i++) same[i] = i;
        return new ProjectionExec(input, same, out);
    }

    PhysicalExpr compileExpr(LogicalExpr e, Schema input) {
        if (e instanceof Column c) {
            int idx = input.indexOf(c.name());
            if (idx < 0) {
                throw new IllegalArgumentException("Unknown column '" + c.name()
                        + "'; available: " + input.fields().stream()
                        .map(org.gorpipe.gornew.api.Field::name).toList());
            }
            return new ColumnExpr(idx, input.field(idx).type());
        }
        if (e instanceof Literal l) {
            return new LiteralExpr(l.value(), l.type());
        }
        if (e instanceof BinaryExpr b) {
            PhysicalExpr left = compileExpr(b.left(), input);
            PhysicalExpr right = compileExpr(b.right(), input);
            if (b.op() == BinaryOp.AND) return new AndExpr(left, right);
            if (b.op() == BinaryOp.OR) return new OrExpr(left, right);
            if (b.op().isArithmetic()) {
                DataType type = b.resolveType(input);
                return new ArithExpr(left, b.op(), right, type);
            }
            return new CompareExpr(left, b.op(), right);
        }
        if (e instanceof FunctionCall fc) {
            GorFunction fn = FunctionRegistry.get(fc.name());
            if (fn == null) throw new IllegalArgumentException("Unknown function: " + fc.name());
            List<PhysicalExpr> pArgs = new ArrayList<>(fc.args().size());
            for (LogicalExpr a : fc.args()) pArgs.add(compileExpr(a, input));
            DataType type = fc.resolveType(input);
            return new FunctionCallExpr(fn, pArgs, type);
        }
        throw new IllegalStateException("Unknown expression: " + e);
    }

    @SuppressWarnings("unused")
    private static boolean isNumeric(DataType t) {
        return t == DataType.INT || t == DataType.LONG || t == DataType.DOUBLE;
    }
}
