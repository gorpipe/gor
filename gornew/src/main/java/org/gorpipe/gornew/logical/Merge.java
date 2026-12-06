package org.gorpipe.gornew.logical;

import org.gorpipe.gornew.flow.StepFlow;
import org.gorpipe.gornew.flow.InputFlow;
import org.gorpipe.gornew.flow.RowEffect;
import org.gorpipe.gornew.flow.Flows;
import org.gorpipe.gornew.flow.OutColumn;
import org.gorpipe.gornew.flow.ColumnRef;
import java.util.ArrayList;
import org.gorpipe.gornew.api.Schema;

import java.util.List;

/**
 * MERGE: two inputs interleaved by position.
 *
 * Rows at the same position go left first, unless {@code tieCols} ({@code -c}) name columns to
 * order them by, as SORT's {@code -c} does; when those tie too, left first again. Old gorpipe,
 * without {@code -c}, orders rows at the same position by the rest of their text — gornew does
 * not, so that a MERGE reads only the columns it orders by (see docs/gornew-architecture.md).
 *
 * @param tieCols the columns {@code -c} names, by name; each is the same column of both sides
 */
public record Merge(LogicalPlan left, LogicalPlan right, List<SortCol> tieCols) implements LogicalPlan {

    public Merge {
        tieCols = List.copyOf(tieCols);
    }

    public Merge(LogicalPlan left, LogicalPlan right) {
        this(left, right, List.of());
    }

    /**
     * The left input's columns, then the right's that the left does not have, matched by name
     * regardless of case — as old gorpipe has it. A row from either side is empty in the columns
     * its side lacks. A column both sides have keeps its type if they agree on it, and is text
     * if they do not.
     */
    @Override
    public Schema schema() {
        Schema ls = left.schema();
        Schema rs = right.schema();
        java.util.List<org.gorpipe.gornew.api.Field> fields = new java.util.ArrayList<>(ls.fields());
        for (int j = 0; j < ls.size(); j++) {
            int k = indexOfIgnoreCase(rs, ls.field(j).name());
            if (k >= 0 && j >= 2 && rs.field(k).type() != ls.field(j).type()) {
                fields.set(j, new org.gorpipe.gornew.api.Field(ls.field(j).name(),
                        org.gorpipe.gornew.api.DataType.STRING));
            }
        }
        for (int k = 2; k < rs.size(); k++) {
            if (indexOfIgnoreCase(ls, rs.field(k).name()) < 0) fields.add(rs.field(k));
        }
        return new Schema(fields, ls.genomicOrdered() && rs.genomicOrdered());
    }

    /** For each column of the merged schema, where it is in {@code side}, or -1. */
    public static int[] layout(Schema merged, Schema side) {
        int[] at = new int[merged.size()];
        for (int j = 0; j < at.length; j++) {
            at[j] = j < 2 ? j : indexOfIgnoreCase(side, merged.field(j).name());
        }
        return at;
    }

    private static int indexOfIgnoreCase(Schema s, String name) {
        for (int i = 0; i < s.size(); i++) {
            if (s.field(i).name().equalsIgnoreCase(name)) return i;
        }
        return -1;
    }

    /** Chrom, Pos and the {@code -c} columns — only the numeric ones with {@code numeric}. */
    private List<String> read(Schema s, boolean numeric) {
        java.util.Set<String> cols = new java.util.LinkedHashSet<>(Flows.genomicKey(s));
        for (SortCol c : tieCols) {
            if (!numeric || c.numeric()) cols.add(c.name());
        }
        return Flows.inInputOrder(s, cols);
    }

    @Override
    public List<LogicalPlan> children() {
        return List.of(left, right);
    }

    @Override
    public String toString() {
        return "Merge";
    }


    /**
     * MERGE: two inputs interleaved by position, laid out to the left's columns followed by the
     * right's extra ones. Each output column comes from whichever input has it. What is read is
     * the position, as a number, and the {@code -c} columns: numbers for those compared as numbers.
     */
    @Override
    public StepFlow flow(List<Schema> inputs) {
        Schema ls = inputs.get(0);
        Schema rs = inputs.get(1);
        Schema merged = new Merge(left, right, tieCols).schema();
        int[] leftAt = layout(merged, ls);
        int[] rightAt = layout(merged, rs);
        List<OutColumn> out = new ArrayList<>(merged.size());
        for (int j = 0; j < merged.size(); j++) {
            List<ColumnRef> sources = new ArrayList<>(2);
            if (leftAt[j] >= 0) sources.add(new ColumnRef(0, leftAt[j], ls.field(leftAt[j]).name()));
            if (rightAt[j] >= 0) sources.add(new ColumnRef(1, rightAt[j], rs.field(rightAt[j]).name()));
            out.add(OutColumn.carried(merged.field(j).name(), sources.toArray(new ColumnRef[0])));
        }
        return new StepFlow("merge", toString(),
                List.of(new InputFlow(Flows.names(ls), read(ls, false), read(ls, true)),
                        new InputFlow(Flows.names(rs), read(rs, false), read(rs, true))),
                out, RowEffect.COMBINED);
    }
}
