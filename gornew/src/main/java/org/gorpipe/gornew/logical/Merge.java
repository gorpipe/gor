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
 * The columns are old gorpipe's: the left input's, then the right's the left does not have,
 * matched by name regardless of case; with {@code intersect} ({@code -i}) Chrom, Pos and the
 * columns both have, in the right's order and spelling. A row is {@code emptyValue}
 * ({@code -e}) in the columns its side lacks. {@code addSource} ({@code -s}) adds a column
 * Source, L or R, and makes the header valid as old gorpipe does.
 *
 * @param tieCols the columns {@code -c} names, by name; each is the same column of both sides
 */
public record Merge(LogicalPlan left, LogicalPlan right, List<SortCol> tieCols, boolean intersect,
                    boolean addSource, String emptyValue) implements LogicalPlan {

    public Merge {
        tieCols = List.copyOf(tieCols);
        emptyValue = emptyValue == null ? "" : emptyValue;
    }

    public Merge(LogicalPlan left, LogicalPlan right) {
        this(left, right, List.of());
    }

    public Merge(LogicalPlan left, LogicalPlan right, List<SortCol> tieCols) {
        this(left, right, tieCols, false, false, "");
    }

    /**
     * The merged columns before the header is made valid, and where each is on either side:
     * its index there, or -1 when that side has none — the Source column is on neither.
     */
    private record Shape(List<String> names, List<org.gorpipe.gornew.api.DataType> types,
                         int[] leftAt, int[] rightAt, int source) {}

    private Shape shape(Schema ls, Schema rs) {
        List<String> names = new ArrayList<>();
        List<Integer> la = new ArrayList<>();
        List<Integer> ra = new ArrayList<>();
        for (int j = 0; j < 2; j++) {
            names.add(ls.field(j).name());
            la.add(j);
            ra.add(j);
        }
        if (intersect) {
            for (int k = 2; k < rs.size(); k++) {
                int j = indexOfIgnoreCase(ls, rs.field(k).name(), 2);
                if (j < 0) continue;
                names.add(rs.field(k).name());
                la.add(j);
                ra.add(k);
            }
        } else {
            for (int j = 2; j < ls.size(); j++) {
                names.add(ls.field(j).name());
                la.add(j);
                ra.add(indexOfIgnoreCase(rs, ls.field(j).name(), 2));
            }
            for (int k = 2; k < rs.size(); k++) {
                if (indexOfIgnoreCase(ls, rs.field(k).name(), 2) >= 0) continue;
                names.add(rs.field(k).name());
                la.add(-1);
                ra.add(k);
            }
        }
        // Old gorpipe takes each merged column from the first column of its name on a side,
        // ignoring case — unless both sides have the same names, when rows go as they are.
        if (!sameNames(ls, rs)) {
            for (int j = 2; j < names.size(); j++) {
                la.set(j, indexOfIgnoreCase(ls, names.get(j), 2));
                ra.set(j, indexOfIgnoreCase(rs, names.get(j), 2));
            }
        }
        List<org.gorpipe.gornew.api.DataType> types = new ArrayList<>();
        for (int j = 0; j < names.size(); j++) {
            int l = la.get(j);
            int r = ra.get(j);
            org.gorpipe.gornew.api.DataType t = l >= 0 ? ls.field(l).type() : rs.field(r).type();
            // Text when the sides disagree, or when a side without the column fills it with text.
            boolean mixed = l >= 0 && r >= 0 && j >= 2 && ls.field(l).type() != rs.field(r).type();
            boolean filled = (l < 0 || r < 0) && !emptyValue.isEmpty();
            types.add(mixed || filled ? org.gorpipe.gornew.api.DataType.STRING : t);
        }
        int source = -1;
        if (addSource) {
            source = names.size();
            names.add("Source");
            types.add(org.gorpipe.gornew.api.DataType.STRING);
            la.add(-1);
            ra.add(-1);
        }
        return new Shape(names, types, la.stream().mapToInt(Integer::intValue).toArray(),
                ra.stream().mapToInt(Integer::intValue).toArray(), source);
    }

    /** The names as they go out: made a valid header, as old gorpipe does, only with -s. */
    private List<String> outputNames(Shape sh) {
        return addSource ? Joins.validHeader(sh.names()) : sh.names();
    }

    @Override
    public Schema schema() {
        Schema ls = left.schema();
        Schema rs = right.schema();
        Shape sh = shape(ls, rs);
        List<String> names = outputNames(sh);
        List<org.gorpipe.gornew.api.Field> fields = new ArrayList<>(names.size());
        for (int j = 0; j < names.size(); j++) {
            fields.add(new org.gorpipe.gornew.api.Field(names.get(j), sh.types().get(j)));
        }
        return new Schema(fields, ls.genomicOrdered() && rs.genomicOrdered());
    }

    /** For each merged column, where it is in the left input, or -1. */
    public int[] leftLayout() {
        return shape(left.schema(), right.schema()).leftAt().clone();
    }

    /** For each merged column, where it is in the right input, or -1. */
    public int[] rightLayout() {
        return shape(left.schema(), right.schema()).rightAt().clone();
    }

    /** The Source column's index, or -1 without {@code -s}. */
    public int sourceColumn() {
        return shape(left.schema(), right.schema()).source();
    }

    /** Whether both sides have the same columns after Chrom and Pos, by name regardless of case. */
    private static boolean sameNames(Schema ls, Schema rs) {
        if (ls.size() != rs.size()) return false;
        for (int i = 2; i < ls.size(); i++) {
            if (!ls.field(i).name().equalsIgnoreCase(rs.field(i).name())) return false;
        }
        return true;
    }

    private static int indexOfIgnoreCase(Schema s, String name, int from) {
        for (int i = from; i < s.size(); i++) {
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
     * MERGE: two inputs interleaved by position, laid out to the merged columns. Each comes from
     * whichever input has it; Source is made. What is read is the position, as a number, and the
     * {@code -c} columns: numbers for those compared as numbers.
     */
    @Override
    public StepFlow flow(List<Schema> inputs) {
        Schema ls = inputs.get(0);
        Schema rs = inputs.get(1);
        Shape sh = shape(ls, rs);
        List<String> names = outputNames(sh);
        List<OutColumn> out = new ArrayList<>(names.size());
        for (int j = 0; j < names.size(); j++) {
            if (j == sh.source()) {
                out.add(OutColumn.produced(names.get(j)));
                continue;
            }
            List<ColumnRef> sources = new ArrayList<>(2);
            int l = sh.leftAt()[j];
            int r = sh.rightAt()[j];
            if (l >= 0) sources.add(new ColumnRef(0, l, ls.field(l).name()));
            if (r >= 0) sources.add(new ColumnRef(1, r, rs.field(r).name()));
            out.add(OutColumn.carried(names.get(j), sources.toArray(new ColumnRef[0])));
        }
        if (addSource) out = Joins.withNaming(out, sh.names());
        return new StepFlow("merge", toString(),
                List.of(new InputFlow(Flows.names(ls), read(ls, false), read(ls, true)),
                        new InputFlow(Flows.names(rs), read(rs, false), read(rs, true))),
                out, RowEffect.COMBINED);
    }
}
