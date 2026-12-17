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
import org.gorpipe.gornew.physical.expr.DoubleCastExpr;
import org.gorpipe.gornew.physical.expr.LazyIfExpr;
import org.gorpipe.gornew.physical.expr.ShortCircuitExpr;
import org.gorpipe.gornew.physical.expr.FunctionCallExpr;
import org.gorpipe.gornew.physical.expr.LiteralExpr;
import org.gorpipe.gornew.physical.expr.OrExpr;

import java.util.ArrayList;
import java.util.List;

public class QueryPlanner {

    /** Steps already planned, by identity, that {@link #plan} hands back as they are. */
    private final java.util.Map<LogicalPlan, PhysicalPlan> preplanned =
            java.util.Collections.synchronizedMap(new java.util.IdentityHashMap<>());

    /**
     * {@code plan}, with {@code input} — a step somewhere in it — taken to be planned already as
     * {@code inputPlan}: so PGOR can run a WRITE once over what its partitions gave.
     */
    public PhysicalPlan planOver(LogicalPlan plan, LogicalPlan input, PhysicalPlan inputPlan) {
        preplanned.put(input, inputPlan);
        try {
            return plan(plan);
        } finally {
            preplanned.remove(input);
        }
    }

    /** The step's plan when {@link #planOver} gave it, or null. */
    protected PhysicalPlan preplanned(LogicalPlan logical) {
        return preplanned.get(logical);
    }

    public PhysicalPlan plan(LogicalPlan logical) {
        PhysicalPlan pre = preplanned(logical);
        if (pre != null) return pre;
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
        if (logical instanceof org.gorpipe.gornew.logical.InSet is) {
            Schema in = is.input().schema();
            int[] keys = new int[is.keyCols().size()];
            for (int i = 0; i < keys.length; i++) keys[i] = in.indexOf(is.keyCols().get(i));
            @SuppressWarnings("unchecked")
            java.util.function.Supplier<java.util.Map<String, ?>> set =
                    (java.util.function.Supplier<java.util.Map<String, ?>>) is.table();
            return new org.gorpipe.gornew.physical.InSetExec(plan(is.input()), is.schema(), keys, set,
                    is.negate(), is.column() != null, is.caseInsensitive());
        }
        if (logical instanceof org.gorpipe.gornew.logical.Split sp) {
            Schema in = sp.input().schema();
            int[] cols = new int[sp.columns().size()];
            for (int i = 0; i < cols.length; i++) cols[i] = in.indexOf(sp.columns().get(i));
            return new org.gorpipe.gornew.physical.SplitExec(plan(sp.input()), cols, sp.separator(), sp.empty());
        }
        if (logical instanceof org.gorpipe.gornew.logical.MapLookup m) {
            Schema in = m.input().schema();
            int[] keys = new int[m.keyCols().size()];
            for (int i = 0; i < keys.length; i++) keys[i] = in.indexOf(m.keyCols().get(i));
            @SuppressWarnings("unchecked")
            java.util.function.Supplier<java.util.Map<String, org.gorpipe.gornew.physical.MapTable.Entry>> table =
                    (java.util.function.Supplier<java.util.Map<String, org.gorpipe.gornew.physical.MapTable.Entry>>) m.table();
            return new org.gorpipe.gornew.physical.MapExec(plan(m.input()), m.schema(), keys, table,
                    m.missing(), m.outNames().size(), m.caseInsensitive());
        }
        if (logical instanceof org.gorpipe.gornew.logical.Distinct d) {
            return new org.gorpipe.gornew.physical.DistinctExec(plan(d.input()));
        }
        if (logical instanceof org.gorpipe.gornew.logical.CsvSel c) {
            Schema in = c.input().schema();
            return new org.gorpipe.gornew.physical.CsvSelExec(plan(c.input()), c.schema(),
                    indices(in, c.groupCols()), in.indexOf(c.bucketCol()), in.indexOf(c.valuesCol()), c.valSize(),
                    c.sep(), c.unknown(), c.tagCol() != null, c.hide(), c.table());
        }
        if (logical instanceof org.gorpipe.gornew.logical.RowNumber rn) {
            return new org.gorpipe.gornew.physical.RowNumberExec(plan(rn.input()), rn.schema(),
                    indices(rn.input().schema(), rn.groupCols()));
        }
        if (logical instanceof org.gorpipe.gornew.logical.Granno g) {
            return new org.gorpipe.gornew.physical.GrannoExec(plan(g.input()), g.schema(), g.mode(), g.binSize(),
                    g.aggs(), indices(g.input().schema(), g.groupCols()), g.setLen(), g.sep());
        }
        if (logical instanceof org.gorpipe.gornew.logical.ThrowIf t) {
            PhysicalPlan child = plan(t.input());
            PhysicalExpr pe = compileExpr(t.predicate(), t.input().schema());
            return new org.gorpipe.gornew.physical.ThrowIfExec(child, pe, t.errorMessage(), t.retriable());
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
        if (logical instanceof org.gorpipe.gornew.logical.Replace r) {
            // Each value is worked out from the row as it came in, added as a column of its own,
            // and put in its column's place, under its name, at the end.
            Schema in = r.input().schema();
            PhysicalPlan p = plan(r.input());
            List<org.gorpipe.gornew.api.Field> fields = new ArrayList<>(in.fields());
            int[] idx = new int[in.size()];
            for (int i = 0; i < idx.length; i++) idx[i] = i;
            for (int k = 0; k < r.columns().size(); k++) {
                PhysicalExpr pe = compileExpr(r.exprs().get(k), in);
                String temp = "__replaced_" + k;
                while (in.indexOf(temp) >= 0) temp = "_" + temp;
                fields.add(new org.gorpipe.gornew.api.Field(temp, r.exprs().get(k).resolveType(in)));
                p = new CalcExec(p, pe, new Schema(new ArrayList<>(fields), in.genomicOrdered()));
                idx[in.indexOf(r.columns().get(k))] = in.size() + k;
            }
            return new ProjectionExec(p, idx, r.schema());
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
                "Use BridgedQueryPlanner from gornew-oldgor for old-command support.");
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
        return compileExpr(e, input, null);
    }

    /**
     * Compiles the expression as part of one worked out as {@code context}, a type of number, or
     * null where it stands on its own.
     *
     * Old gorpipe types an expression as a whole, and reads every number in it as that type: in
     * {@code (Count + 1) / 2}, a double, Count is a double, NaN where its cell is empty, and
     * {@code Count + 1} is added as doubles; in {@code Count * 1000000 + Big}, a long, the
     * multiplication is done in longs. So arithmetic is worked out in the widest of its own type
     * and the type of the expression it is part of; a comparison of numbers reads both sides as
     * the wider of the two; an IF's branches are worked out as the IF is. A function's arguments,
     * and an IF's condition, are expressions of their own.
     */
    private PhysicalExpr compileExpr(LogicalExpr e, Schema input, DataType context) {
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
            if (b.op() == BinaryOp.AND || b.op() == BinaryOp.OR) {
                PhysicalExpr left = compileExpr(b.left(), input, null);
                PhysicalExpr right = compileExpr(b.right(), input, null);
                if (mayFail(b.right(), input)) return new ShortCircuitExpr(b.op() == BinaryOp.AND, left, right);
                return b.op() == BinaryOp.AND ? new AndExpr(left, right) : new OrExpr(left, right);
            }
            if (b.op().isArithmetic()) {
                DataType type = wider(b.resolveType(input), context);
                return new ArithExpr(compileExpr(b.left(), input, type), b.op(),
                        compileExpr(b.right(), input, type), type);
            }
            DataType lt = b.left().resolveType(input);
            DataType rt = b.right().resolveType(input);
            DataType both = lt.isNumeric() && rt.isNumeric() ? wider(lt, rt) : null;
            return new CompareExpr(compileExpr(b.left(), input, both), b.op(),
                    compileExpr(b.right(), input, both));
        }
        if (e instanceof FunctionCall fc) {
            GorFunction fn = FunctionRegistry.get(fc.name());
            if (fn == null) throw new IllegalArgumentException("Unknown function: " + fc.name());
            if (fn instanceof org.gorpipe.gornew.functions.TextFn t) {
                fn = t.withQuotedItems(fc.args().stream().skip(1)
                        .allMatch(a -> a instanceof Literal));
            }
            if (fn instanceof org.gorpipe.gornew.functions.ListFilterFn lf) {
                if (!(fc.args().size() >= 2 && fc.args().get(1) instanceof Literal l
                        && l.value() instanceof String text)) {
                    throw new IllegalArgumentException("listfilter takes its filter quoted");
                }
                LogicalExpr inner = org.gorpipe.gornew.parser.QueryParser.parseItemFilter(text);
                Schema items = org.gorpipe.gornew.functions.ListFilterFn.ITEMS;
                if (inner.resolveType(items) != DataType.BOOLEAN) {
                    throw new IllegalArgumentException("listfilter takes a condition: " + text);
                }
                fn = lf.withFilter(compileExpr(inner, items, null));
            }
            DataType type = fc.resolveType(input);
            boolean isIf = fc.name().equalsIgnoreCase("if");
            // An IF of whole numbers in a double is a double; it has no long form to widen to.
            DataType branches = isIf && type.isNumeric()
                    && wider(type, context) == DataType.DOUBLE ? DataType.DOUBLE : null;
            List<PhysicalExpr> pArgs = new ArrayList<>(fc.args().size());
            for (int i = 0; i < fc.args().size(); i++) {
                LogicalExpr arg = fc.args().get(i);
                DataType argContext = isIf ? (i > 0 ? branches : null) : argContext(fc.name(), arg.resolveType(input));
                PhysicalExpr a = compileExpr(arg, input, argContext);
                if (branches != null && i > 0 && a.type() != DataType.DOUBLE) a = new DoubleCastExpr(a);
                pArgs.add(a);
            }
            DataType out = branches != null ? branches : type;
            if (isIf && (mayFail(fc.args().get(1), input) || mayFail(fc.args().get(2), input))) {
                return new LazyIfExpr(pArgs.get(0), pArgs.get(1), pArgs.get(2), out);
            }
            return new FunctionCallExpr(fn, pArgs, out);
        }
        throw new IllegalStateException("Unknown expression: " + e);
    }

    /**
     * The type old gorpipe works a function's argument of this type out as: a number given to
     * FLOAT as a double, so an empty whole-number cell is NaN; a whole number given to INT as a
     * long, so it is checked against an int's range rather than overflowing. Null: as its own.
     */
    private static DataType argContext(String fn, DataType argType) {
        if (!argType.isNumeric()) return null;
        return switch (fn.toLowerCase(java.util.Locale.ROOT)) {
            case "float", "form", "gform", "eform" -> DataType.DOUBLE;
            case "int" -> argType == DataType.DOUBLE ? DataType.DOUBLE : DataType.LONG;
            default -> null;
        };
    }

    /** Whether working the expression out can fail on a row (see GorFunction#mayFail). */
    private static boolean mayFail(LogicalExpr e, Schema input) {
        return switch (e) {
            case FunctionCall f -> {
                GorFunction fn = FunctionRegistry.get(f.name());
                List<DataType> types = f.args().stream().map(a -> a.resolveType(input)).toList();
                yield (fn != null && fn.mayFail(types)) || f.args().stream().anyMatch(a -> mayFail(a, input));
            }
            case BinaryExpr b -> mayFail(b.left(), input) || mayFail(b.right(), input);
            default -> false;
        };
    }

    /** The wider of two types of number; a type that is not a number, or no context, keeps the type. */
    private static DataType wider(DataType own, DataType context) {
        if (context == null || !own.isNumeric() || !context.isNumeric()) return own;
        if (own == DataType.DOUBLE || context == DataType.DOUBLE) return DataType.DOUBLE;
        if (own == DataType.LONG || context == DataType.LONG) return DataType.LONG;
        return DataType.INT;
    }

    @SuppressWarnings("unused")
    private static boolean isNumeric(DataType t) {
        return t == DataType.INT || t == DataType.LONG || t == DataType.DOUBLE;
    }

    private static int[] indices(Schema in, List<String> columns) {
        int[] idx = new int[columns.size()];
        for (int i = 0; i < idx.length; i++) idx[i] = in.indexOf(columns.get(i));
        return idx;
    }
}
