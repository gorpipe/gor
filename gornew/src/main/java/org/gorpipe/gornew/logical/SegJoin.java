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
 * JOIN of positions and segments — {@code -snpseg}, {@code -segseg}, {@code -segsnp},
 * {@code -varseg}, and {@code -snpsnp} with the options the plain position join does not take —
 * as old gorpipe's {@code SegOverlap} answers it.
 *
 * Each side's rows are spans: a position is the base at it, a segment runs from after its
 * position to its stop (the third column), and a variant ({@code -varseg}, left only) covers its
 * Ref. A left row joins the right rows whose spans come within {@code fuzz} bases of its own and,
 * with {@code -xl} and {@code -xr}, share the text of those columns.
 *
 * The output is old gorpipe's: the left columns, the distance between the spans unless
 * {@code -r} or a position join without {@code -f}, then the right columns from its Pos on —
 * from after its Pos, or its stop, with {@code -r}.
 */
public record SegJoin(LogicalPlan left, LogicalPlan right, Options options) implements LogicalPlan {

    /** What a side's rows are. */
    public enum Kind {
        /** The base at the position: {@code (pos-1, pos]}. */
        SNP,
        /** From after the position to the stop in the third column: {@code (pos, stop]}. */
        SEG,
        /** The bases of the Ref, from the position on: {@code (pos-1, pos-1+len(Ref)]}. */
        VAR
    }

    /**
     * @param leftKind    what the left rows are
     * @param rightKind   what the right rows are: SNP or SEG
     * @param mode        what goes out (VARJOIN's modes, which JOIN shares)
     * @param plain       {@code -r}: no distance, and the right side's span columns left out
     * @param lRef        the left Ref column, by name, for a VAR left side; else null
     * @param fuzz        {@code -f}: how far apart two spans may be and still join
     * @param maxSeg      how far back from a left row a right one may start and still be read
     * @param emptyValue  the right columns of a left row without a match, with {@code -l}
     * @param rightPrefix put before each right column's name, with an underscore, when not empty
     * @param leftEq      {@code -xl}: left columns whose text a right row must share
     * @param rightEq     {@code -xr}: the right columns it shares it in
     * @param eqIgnoreCase {@code -xcis}: that text compared regardless of case
     */
    public record Options(Kind leftKind, Kind rightKind, VarJoin.Mode mode, boolean plain, String lRef,
                          int fuzz, int maxSeg, String emptyValue, String rightPrefix,
                          List<String> leftEq, List<String> rightEq, boolean eqIgnoreCase) {
        public Options {
            leftEq = List.copyOf(leftEq);
            rightEq = List.copyOf(rightEq);
            if (rightKind == Kind.VAR) throw new IllegalArgumentException("A right side of variants is not joined here");
        }

        /** A join of positions with positions and no fuzz: old gorpipe writes no distance. */
        boolean positionsOnly() {
            return leftKind == Kind.SNP && rightKind == Kind.SNP && fuzz == 0;
        }

        /** Whether the output has the distance between the spans, after the left columns. */
        public boolean distance() {
            return !plain && !positionsOnly();
        }

        /**
         * The first right column that goes out: its Pos, or with {@code -r} the one after its
         * span — after Pos for a position, after the stop for a segment. Old gorpipe names the
         * join by its options, so a {@code -varseg} is a segment join here.
         */
        int rightFrom() {
            if (positionsOnly()) return 2;
            if (!plain) return 1;
            return rightKind == Kind.SEG ? 3 : 2;
        }
    }

    @Override
    public Schema schema() {
        Schema ls = left.schema();
        Schema rs = right.schema();
        if (!ls.genomicOrdered())
            throw new IllegalArgumentException("JOIN left input must be genomically ordered");
        if (!rs.genomicOrdered())
            throw new IllegalArgumentException("JOIN right input must be genomically ordered");
        List<String> names = outputNames(ls, rs);
        VarJoin.Mode mode = options.mode();
        List<Field> fields = new ArrayList<>(names.size());
        if (mode == VarJoin.Mode.INVERSE) {
            for (int i = 0; i < rs.size(); i++) fields.add(new Field(names.get(i), rs.field(i).type()));
            return new Schema(fields, true);
        }
        for (int i = 0; i < ls.size(); i++) fields.add(new Field(names.get(i), ls.field(i).type()));
        if (mode == VarJoin.Mode.COUNT) {
            fields.add(new Field(names.get(ls.size()), DataType.INT));
            return new Schema(fields, true);
        }
        if (mode == VarJoin.Mode.JOIN || mode == VarJoin.Mode.LEFT) {
            int at = ls.size();
            if (options.distance()) fields.add(new Field(names.get(at++), DataType.INT));
            for (int i : rightOutput(rs)) fields.add(new Field(names.get(at++), rs.field(i).type()));
        }
        return new Schema(fields, true);
    }

    /** The right columns that go out, by index: none unless the mode joins them. */
    public int[] rightOutput(Schema rs) {
        VarJoin.Mode mode = options.mode();
        if (mode != VarJoin.Mode.JOIN && mode != VarJoin.Mode.LEFT) return new int[0];
        int from = options.rightFrom();
        int[] out = new int[Math.max(0, rs.size() - from)];
        for (int k = 0; k < out.length; k++) out[k] = from + k;
        return out;
    }

    private String rightName(Schema rs, int i) {
        String name = rs.field(i).name();
        return options.rightPrefix().isEmpty() ? name : options.rightPrefix() + "_" + name;
    }

    /** The output's names before old gorpipe makes them a valid header. */
    private List<String> rawNames(Schema ls, Schema rs) {
        VarJoin.Mode mode = options.mode();
        if (mode == VarJoin.Mode.INVERSE) {
            List<String> names = new ArrayList<>(rs.size());
            for (int i = 0; i < rs.size(); i++) names.add(rightName(rs, i));
            return names;
        }
        List<String> names = new ArrayList<>(Flows.names(ls));
        if (mode == VarJoin.Mode.COUNT) names.add("OverlapCount");
        if (mode == VarJoin.Mode.JOIN || mode == VarJoin.Mode.LEFT) {
            if (options.distance()) names.add("distance");
            for (int i : rightOutput(rs)) names.add(rightName(rs, i));
        }
        return names;
    }

    private List<String> outputNames(Schema ls, Schema rs) {
        VarJoin.Mode mode = options.mode();
        // -i and -n hand on the left header as it is.
        if (mode == VarJoin.Mode.INCLUDE || mode == VarJoin.Mode.EXCLUDE) return Flows.names(ls);
        return Joins.validHeader(rawNames(ls, rs));
    }

    @Override
    public List<LogicalPlan> children() { return List.of(left, right); }

    @Override
    public String toString() {
        return "SegJoin(" + options.leftKind() + "-" + options.rightKind() + ", " + options.mode() + ")";
    }

    /**
     * The left columns whole, then what the mode hands on. Each side's span is read — Chrom, Pos,
     * and a segment's stop or a variant's Ref — and the -xl and -xr columns.
     */
    @Override
    public StepFlow flow(List<Schema> inputs) {
        Schema ls = inputs.get(0);
        Schema rs = inputs.get(1);
        List<String> names = outputNames(ls, rs);
        List<InputFlow> ins = List.of(
                new InputFlow(Flows.names(ls), used(ls, options.leftKind(), options.lRef(), options.leftEq()),
                        numeric(ls, options.leftKind())),
                new InputFlow(Flows.names(rs), used(rs, options.rightKind(), null, options.rightEq()),
                        numeric(rs, options.rightKind())));
        VarJoin.Mode mode = options.mode();
        List<OutColumn> out = new ArrayList<>(names.size());
        if (mode == VarJoin.Mode.INVERSE) {
            for (int i = 0; i < rs.size(); i++) {
                out.add(OutColumn.carried(names.get(i), new ColumnRef(1, i, rs.field(i).name())));
            }
            return new StepFlow("join", toString(), ins, Joins.withNaming(out, rawNames(ls, rs)), RowEffect.PAIRED);
        }
        for (int i = 0; i < ls.size(); i++) {
            out.add(OutColumn.carried(names.get(i), new ColumnRef(0, i, ls.field(i).name())));
        }
        if (mode == VarJoin.Mode.COUNT) out.add(OutColumn.produced(names.get(ls.size())));
        if (mode == VarJoin.Mode.JOIN || mode == VarJoin.Mode.LEFT) {
            int at = ls.size();
            if (options.distance()) out.add(OutColumn.produced(names.get(at++)));
            for (int i : rightOutput(rs)) {
                out.add(OutColumn.carried(names.get(at++), new ColumnRef(1, i, rs.field(i).name())));
            }
        }
        if (mode != VarJoin.Mode.INCLUDE && mode != VarJoin.Mode.EXCLUDE) out = Joins.withNaming(out, rawNames(ls, rs));
        return new StepFlow("join", toString(), ins, out, RowEffect.PAIRED);
    }

    /** The columns read as numbers: Chrom and Pos, and a segment's stop. */
    private static List<String> numeric(Schema s, Kind kind) {
        List<String> n = new ArrayList<>(Flows.genomicKey(s));
        if (kind == Kind.SEG) n.add(s.field(2).name());
        return n;
    }

    private static List<String> used(Schema s, Kind kind, String ref, List<String> eq) {
        Set<String> used = new LinkedHashSet<>(Flows.genomicKey(s));
        if (kind == Kind.SEG) used.add(s.field(2).name());
        if (kind == Kind.VAR) used.add(s.field(s.indexOf(ref)).name());
        for (String c : eq) used.add(s.field(s.indexOf(c)).name());
        return Flows.inInputOrder(s, used);
    }
}
