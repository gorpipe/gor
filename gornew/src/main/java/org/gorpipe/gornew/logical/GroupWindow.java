package org.gorpipe.gornew.logical;

import org.gorpipe.gornew.flow.StepFlow;
import org.gorpipe.gornew.flow.InputFlow;
import org.gorpipe.gornew.flow.RowEffect;
import org.gorpipe.gornew.flow.Flows;
import org.gorpipe.gornew.flow.OutColumn;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.Field;
import org.gorpipe.gornew.api.Schema;

import java.util.ArrayList;
import java.util.List;

/**
 * GROUP. Output columns follow old gorpipe exactly: the position columns first — Chrom, bpStart,
 * bpStop for a real bin, or Chrom, Pos when the bin size is 1 — then the {@code -gc} grouping
 * columns, then allCount and distCount, then the per-column aggregates.
 *
 * @param groupCols {@code -gc} columns; rows are grouped by these within each bin
 * @param setLen    truncation length for {@code -set} and {@code -lis} output
 * @param sep       separator for {@code -set} and {@code -lis} output
 */
public record GroupWindow(LogicalPlan input, BinMode mode, int binSize, List<AggSpec> aggs,
                          List<String> groupCols, int setLen, String sep) implements LogicalPlan {

    private static final int DEFAULT_SET_LEN = 10000;
    private static final String DEFAULT_SEP = ",";

    public GroupWindow {
        aggs = List.copyOf(aggs);
        groupCols = List.copyOf(groupCols);
        if (mode == null) throw new IllegalArgumentException("Bin mode must be non-null");
        if (mode == BinMode.NUMERIC && binSize <= 0) {
            throw new IllegalArgumentException("Bin size must be positive");
        }
    }

    public GroupWindow(LogicalPlan input, BinMode mode, int binSize, List<AggSpec> aggs) {
        this(input, mode, binSize, aggs, List.of(), DEFAULT_SET_LEN, DEFAULT_SEP);
    }

    public GroupWindow(LogicalPlan input, int binSize, List<AggSpec> aggs) {
        this(input, BinMode.NUMERIC, binSize, aggs);
    }

    /** True when the output carries bpStart/bpStop rather than a plain Pos. */
    public boolean isBinned() {
        return mode != BinMode.NUMERIC || binSize > 1;
    }

    @Override
    public Schema schema() {
        Schema in = input.schema();
        if (!in.genomicOrdered()) {
            throw new IllegalArgumentException("GROUP requires a genomic-ordered input (Chrom,Pos)");
        }
        List<Field> out = new ArrayList<>();
        out.add(new Field(in.field(0).name(), DataType.STRING));
        if (isBinned()) {
            out.add(new Field("bpStart", DataType.INT));
            out.add(new Field("bpStop", DataType.INT));
        } else {
            out.add(new Field(in.field(1).name(), DataType.INT));
        }
        for (String g : groupCols) {
            int i = in.indexOf(g);
            if (i < 0) throw new IllegalArgumentException("Unknown grouping column '" + g + "'");
            out.add(new Field(in.field(i).name(), in.field(i).type()));
        }
        for (AggSpec a : aggs) {
            out.add(new Field(a.outCol(), resultType(a)));
        }
        return Schema.ordered(out);
    }

    /**
     * Result type per aggregate. Old gorpipe keeps integer columns integral for min/max/med/sum,
     * promotes avg and std to double, and renders set/lis as text; dis and the counters are ints.
     */
    private static DataType resultType(AggSpec a) {
        return switch (a.fn()) {
            case COUNT, CDIST, DIS -> DataType.INT;
            case SET, LIS -> DataType.STRING;
            case AVG, STD -> DataType.DOUBLE;
            case SUM, MIN, MAX, MED -> switch (a.colKind()) {
                case INT -> DataType.LONG;
                case FLOAT -> DataType.DOUBLE;
                case ANY -> DataType.STRING;
            };
        };
    }

    @Override
    public List<LogicalPlan> children() {
        return List.of(input);
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder("GroupWindow(");
        switch (mode) {
            case NUMERIC -> sb.append("bin=").append(binSize);
            case CHROM -> sb.append("bin=chrom");
            case GENOME -> sb.append("bin=genome");
        }
        if (!groupCols.isEmpty()) sb.append(", gc=").append(groupCols);
        for (AggSpec a : aggs) {
            sb.append(", ").append(a.fn()).append('(')
              .append(a.sourceCol() == null ? "*" : a.sourceCol()).append(')');
        }
        return sb.append(')').toString();
    }


    /**
     * GROUP: rows collapse into new ones, so nothing is carried. Reads Chrom and Pos for the
     * window, the -gc columns and each aggregate's column; -cdist counts distinct whole rows, so
     * it reads all of them. Keys group as text, and -ic, -fc and -sc state how a column is read,
     * so nothing depends on a type worked out from the data.
     */
    @Override
    public StepFlow flow(List<Schema> inputs) {
        Schema in = inputs.get(0);
        List<String> used = new ArrayList<>(Flows.genomicKey(in));
        used.addAll(groupCols());
        for (AggSpec a : aggs()) {
            if (a.sourceCol() != null) used.add(a.sourceCol());
            if (a.fn() == AggFn.CDIST) used.addAll(Flows.names(in));
        }
        List<OutColumn> out = new ArrayList<>();
        for (String name : Flows.names(schema())) out.add(OutColumn.produced(name));
        return new StepFlow("group", toString(),
                List.of(new InputFlow(Flows.names(in), Flows.inInputOrder(in, used), List.of())), out,
                RowEffect.AGGREGATED);
    }
}
