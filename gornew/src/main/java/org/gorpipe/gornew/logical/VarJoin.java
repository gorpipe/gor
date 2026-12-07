package org.gorpipe.gornew.logical;

import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.Field;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.flow.ColumnRef;
import org.gorpipe.gornew.flow.Flows;
import org.gorpipe.gornew.flow.InputFlow;
import org.gorpipe.gornew.flow.OutColumn;
import org.gorpipe.gornew.flow.RowEffect;
import org.gorpipe.gornew.flow.StepFlow;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * VARJOIN: each left variant with the right rows that are the same variant, as old gorpipe joins
 * them. A variant spans its Ref from its position; two are compared when their spans come within
 * {@code fuzz} bases of each other, and joined when their alleles make the same sequence, or, with
 * {@code exact}, when they are written the same way.
 *
 * What goes out depends on the {@link Mode}: the left row with the right row's columns after its
 * Chrom — all of them, or with {@code plain} ({@code -r}) those after its Pos other than its Ref
 * and Alt — the left row alone, the left row with a count of its matches, or the right row alone.
 * With {@code -xl}/{@code -xr} a right row must also share the text of the columns named.
 */
public record VarJoin(LogicalPlan left, LogicalPlan right, Options options) implements LogicalPlan {

    public enum Mode {
        /** Each match: the left row with the right row's columns. */
        JOIN,
        /** As JOIN, and a left row without a match once, its right columns {@code emptyValue}. */
        LEFT,
        /** A left row with a match, once: {@code -i}. */
        INCLUDE,
        /** A left row without a match: {@code -n}. */
        EXCLUDE,
        /** Every left row with its number of matches, as OverlapCount: {@code -ic}. */
        COUNT,
        /** Each right row a left row matches, once, as it is: {@code -ir}. */
        INVERSE
    }

    /**
     * How the variants are joined.
     *
     * @param lRef      the left Ref column, by name — as are the other three
     * @param exact     the same position, Ref and Alt joins too, and {@code fuzz} is 0
     * @param fuzz      how far apart, in bases, two spans may be and still be compared
     * @param maxSeg    how far back from a left variant a right one may start and still reach it
     * @param allShare  how many alleles two variants must share, or -1: the same variant
     * @param rightPrefix put before each right column's name, with an underscore, when not empty
     * @param leftEq    the left columns ({@code -xl}) whose text a right row must share as well,
     *                  in {@code rightEq} ({@code -xr}); none for none
     * @param eqIgnoreCase the shared text compared regardless of case: {@code -xcis}
     */
    public record Options(Mode mode, boolean plain, String lRef, String lAlt, String rRef, String rAlt,
                          boolean exact, int fuzz, int maxSeg, int allShare, String emptyValue,
                          String rightPrefix, List<String> leftEq, List<String> rightEq,
                          boolean eqIgnoreCase) {
        public Options {
            leftEq = List.copyOf(leftEq);
            rightEq = List.copyOf(rightEq);
        }

        public Options(Mode mode, boolean plain, String lRef, String lAlt, String rRef, String rAlt,
                       boolean exact, int fuzz, int maxSeg, int allShare, String emptyValue,
                       String rightPrefix) {
            this(mode, plain, lRef, lAlt, rRef, rAlt, exact, fuzz, maxSeg, allShare, emptyValue,
                    rightPrefix, List.of(), List.of(), false);
        }
    }

    @Override
    public Schema schema() {
        Schema ls = left.schema();
        Schema rs = right.schema();
        if (!ls.genomicOrdered())
            throw new IllegalArgumentException("VARJOIN left input must be genomically ordered");
        if (!rs.genomicOrdered())
            throw new IllegalArgumentException("VARJOIN right input must be genomically ordered");
        List<String> names = outputNames(ls, rs);
        if (options.mode() == Mode.INVERSE) {
            List<Field> fields = new ArrayList<>(rs.size());
            for (int i = 0; i < rs.size(); i++) fields.add(new Field(names.get(i), rs.field(i).type()));
            return new Schema(fields, true);
        }
        int[] rightOut = rightOutput(rs);
        List<Field> fields = new ArrayList<>(names.size());
        for (int i = 0; i < ls.size(); i++) fields.add(new Field(names.get(i), ls.field(i).type()));
        for (int k = 0; k < rightOut.length; k++) {
            fields.add(new Field(names.get(ls.size() + k), rs.field(rightOut[k]).type()));
        }
        if (options.mode() == Mode.COUNT) fields.add(new Field(names.get(ls.size()), DataType.INT));
        return new Schema(fields, true);
    }

    /** The right columns that go out, by index: none unless the mode joins them. */
    public int[] rightOutput(Schema rs) {
        Mode mode = options.mode();
        if (mode != Mode.JOIN && mode != Mode.LEFT) return new int[0];
        int rRef = rs.indexOf(options.rRef());
        int rAlt = rs.indexOf(options.rAlt());
        List<Integer> out = new ArrayList<>(rs.size());
        for (int i = 1; i < rs.size(); i++) {
            if (options.plain() && (i < 2 || i == rRef || i == rAlt)) continue;
            out.add(i);
        }
        int[] a = new int[out.size()];
        for (int k = 0; k < a.length; k++) a[k] = out.get(k);
        return a;
    }

    /** The output's names before old gorpipe makes them a valid header. */
    private List<String> rawNames(Schema ls, Schema rs) {
        List<String> names = new ArrayList<>(Flows.names(ls));
        for (int i : rightOutput(rs)) {
            String name = rs.field(i).name();
            names.add(options.rightPrefix().isEmpty() ? name : options.rightPrefix() + "_" + name);
        }
        if (options.mode() == Mode.COUNT) names.add("OverlapCount");
        return names;
    }

    private List<String> outputNames(Schema ls, Schema rs) {
        Mode mode = options.mode();
        // -ir hands on the right header as it is, each name prefixed with -rprefix.
        if (mode == Mode.INVERSE) {
            List<String> names = new ArrayList<>(rs.size());
            for (int i = 0; i < rs.size(); i++) {
                String name = rs.field(i).name();
                names.add(options.rightPrefix().isEmpty() ? name : options.rightPrefix() + "_" + name);
            }
            return names;
        }
        // -i and -n hand on the left header as it is.
        if (mode == Mode.INCLUDE || mode == Mode.EXCLUDE) return Flows.names(ls);
        return Joins.validHeader(rawNames(ls, rs));
    }

    @Override
    public List<LogicalPlan> children() { return List.of(left, right); }

    @Override
    public String toString() { return "VarJoin"; }

    /**
     * The left columns whole, then the right ones the mode hands on, or the count. Both sides'
     * Ref and Alt are read, whatever goes out: they decide what joins.
     */
    @Override
    public StepFlow flow(List<Schema> inputs) {
        Schema ls = inputs.get(0);
        Schema rs = inputs.get(1);
        List<String> names = outputNames(ls, rs);
        List<InputFlow> ins = List.of(
                new InputFlow(Flows.names(ls), used(ls, options.lRef(), options.lAlt(), options.leftEq()), Flows.genomicKey(ls)),
                new InputFlow(Flows.names(rs), used(rs, options.rRef(), options.rAlt(), options.rightEq()), Flows.genomicKey(rs)));
        if (options.mode() == Mode.INVERSE) {
            List<OutColumn> out = new ArrayList<>(rs.size());
            for (int i = 0; i < rs.size(); i++) {
                out.add(OutColumn.carried(names.get(i), new ColumnRef(1, i, rs.field(i).name())));
            }
            return new StepFlow("varjoin", toString(), ins, out, RowEffect.PAIRED);
        }
        int[] rightOut = rightOutput(rs);
        List<OutColumn> out = new ArrayList<>(names.size());
        for (int i = 0; i < ls.size(); i++) {
            out.add(OutColumn.carried(names.get(i), new ColumnRef(0, i, ls.field(i).name())));
        }
        for (int k = 0; k < rightOut.length; k++) {
            int i = rightOut[k];
            out.add(OutColumn.carried(names.get(ls.size() + k), new ColumnRef(1, i, rs.field(i).name())));
        }
        if (options.mode() == Mode.COUNT) out.add(OutColumn.produced(names.get(ls.size())));
        Mode mode = options.mode();
        if (mode != Mode.INCLUDE && mode != Mode.EXCLUDE) out = Joins.withNaming(out, rawNames(ls, rs));
        return new StepFlow("varjoin", toString(), ins, out, RowEffect.PAIRED);
    }

    private static List<String> used(Schema s, String ref, String alt, List<String> eq) {
        Set<String> used = new LinkedHashSet<>(Flows.genomicKey(s));
        used.add(s.field(s.indexOf(ref)).name());
        used.add(s.field(s.indexOf(alt)).name());
        for (String c : eq) used.add(s.field(s.indexOf(c)).name());
        return Flows.inInputOrder(s, used);
    }
}
