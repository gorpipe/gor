package org.gorpipe.gornew.logical;

import org.gorpipe.gornew.api.Field;
import org.gorpipe.gornew.api.Schema;

import java.util.ArrayList;
import java.util.List;

/**
 * Tiny visitor that walks the logical plan tree and replaces a target node with a replacement,
 * returning a new tree. Records are immutable so untouched subtrees are reused by reference.
 *
 * Every node must be rebuilt through its canonical constructor, passing each component across. A
 * convenience constructor here silently substitutes defaults for whatever it omits, which is not a
 * rewrite but a rewrite plus an unrequested change of query — and PGOR runs this on every query it
 * expands. {@code LogicalPlanRewriterTest} checks each component survives, generically, so a node
 * that gains a field and is missed here fails a test rather than losing data.
 */
public final class LogicalPlanRewriter {

    private LogicalPlanRewriter() {}

    /**
     * Computes output schema for snpsnp-style joins: left cols + right cols[2..] (Chrom/Pos of right excluded).
     * // if right has no data columns beyond Chrom/Pos, loop is a no-op and output equals left schema
     */
    /** A join's output: the left columns, then the right's after its Chrom and Pos, named as old gorpipe names them. */
    static Schema joinSchema(Schema left, Schema right) {
        List<String> names = Joins.outputNames(left, right);
        List<Field> fields = new ArrayList<>(names.size());
        for (int i = 0; i < left.size(); i++) fields.add(new Field(names.get(i), left.field(i).type()));
        for (int i = 2; i < right.size(); i++) {
            fields.add(new Field(names.get(left.size() + i - 2), right.field(i).type()));
        }
        return new Schema(fields, true);
    }

    public static LogicalPlan replace(LogicalPlan plan, LogicalPlan target, LogicalPlan replacement) {
        if (plan == target) return replacement;
        List<LogicalPlan> children = plan.children();
        if (children.isEmpty()) return plan;
        List<LogicalPlan> rewritten = new ArrayList<>(children.size());
        boolean changed = false;
        for (LogicalPlan child : children) {
            LogicalPlan r = replace(child, target, replacement);
            changed |= r != child;
            rewritten.add(r);
        }
        return changed ? withChildren(plan, rewritten) : plan;
    }

    /**
     * The same step over different inputs, every other part of it unchanged.
     *
     * The one place that knows how to rebuild each kind of node, so that a rule rewriting a plan
     * does not need its own copy — and so that the canonical constructors are used everywhere: a
     * convenience constructor here once made PGOR's rewrite drop GROUP's -gc columns.
     *
     * @param children in {@link LogicalPlan#children()} order
     */
    public static LogicalPlan withChildren(LogicalPlan plan, List<LogicalPlan> children) {
        if (plan instanceof Scan) return plan;
        if (plan instanceof Selection s) return new Selection(children.get(0), s.predicate());
        if (plan instanceof MapLookup m) {
            return new MapLookup(children.get(0), m.file(), m.keyCols(), m.outNames(), m.outIdx(),
                    m.missing(), m.caseInsensitive(), m.table(), m.multi());
        }
        if (plan instanceof InSet is) {
            return new InSet(children.get(0), is.file(), is.keyCols(), is.negate(), is.column(),
                    is.caseInsensitive(), is.table());
        }
        if (plan instanceof Split sp) return new Split(children.get(0), sp.columns(), sp.separator(), sp.empty());
        if (plan instanceof RowNumber r) return new RowNumber(children.get(0), r.groupCols());
        if (plan instanceof Distinct) return new Distinct(children.get(0));
        if (plan instanceof CsvSel c) {
            return new CsvSel(children.get(0), c.groupCols(), c.bucketCol(), c.valuesCol(), c.valSize(), c.sep(),
                    c.unknown(), c.tagCol(), c.hide(), c.table(), c.bucketFile(), c.tagFile());
        }
        if (plan instanceof Granno g) {
            return new Granno(children.get(0), g.mode(), g.binSize(), g.aggs(), g.groupCols(), g.setLen(), g.sep());
        }
        if (plan instanceof ThrowIf t) {
            return new ThrowIf(children.get(0), t.predicate(), t.message(), t.retriable(), t.source());
        }
        if (plan instanceof Projection p) return new Projection(children.get(0), p.columns());
        if (plan instanceof Limit l) return new Limit(children.get(0), l.n());
        if (plan instanceof Calc c) return new Calc(children.get(0), c.columnName(), c.expr());
        if (plan instanceof Replace r) return new Replace(children.get(0), r.columns(), r.exprs());
        if (plan instanceof GroupWindow g) {
            return new GroupWindow(children.get(0), g.mode(), g.binSize(), g.aggs(),
                    g.groupCols(), g.setLen(), g.sep());
        }
        if (plan instanceof Merge m) return new Merge(children.get(0), children.get(1), m.tieCols(),
                m.intersect(), m.addSource(), m.emptyValue());
        if (plan instanceof Write w) return new Write(children.get(0), w.path());
        if (plan instanceof Sort s) {
            // Likewise: the one-argument constructor means GENOME with no tie-breakers, which is
            // not what a windowed or -c sort asked for.
            return new Sort(children.get(0), s.mode(), s.window(), s.cols());
        }
        if (plan instanceof Join j) return new Join(children.get(0), children.get(1), j.emptyValue());
        if (plan instanceof LeftJoin lj) {
            return new LeftJoin(children.get(0), children.get(1), lj.emptyValue());
        }
        if (plan instanceof SegJoin sj) {
            return new SegJoin(children.get(0), children.get(1), sj.options());
        }
        if (plan instanceof VarJoin vj) {
            return new VarJoin(children.get(0), children.get(1), vj.options());
        }
        if (plan instanceof AtExtrema a) {
            return new AtExtrema(children.get(0), a.mode(), a.binSize(), a.column(), a.isMax(),
                    a.last(), a.asText(), a.groupCols());
        }
        if (plan instanceof OldCommand oc) {
            return new OldCommand(children.get(0), oc.commandName(), oc.args(), oc.header(), oc.why());
        }
        throw new IllegalArgumentException("Cannot rebuild " + plan.getClass().getSimpleName());
    }

    /** Locates the first Scan node in a left-deep traversal. Used by PGOR expansion. */
    public static Scan findFirstScan(LogicalPlan plan) {
        if (plan instanceof Scan s) return s;
        if (plan.children().isEmpty()) return null;
        return findFirstScan(plan.children().get(0));
    }
}
