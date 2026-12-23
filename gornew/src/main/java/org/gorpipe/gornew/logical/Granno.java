package org.gorpipe.gornew.logical;

import org.gorpipe.gornew.api.Field;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.flow.Flows;
import org.gorpipe.gornew.flow.InputFlow;
import org.gorpipe.gornew.flow.OutColumn;
import org.gorpipe.gornew.flow.RowEffect;
import org.gorpipe.gornew.flow.StepFlow;

import java.util.ArrayList;
import java.util.List;

/**
 * GRANNO: GROUP's aggregates, taken per bin and {@code -gc} group as old gorpipe's GRANNO takes
 * them, and added to every row of the group rather than collapsing it. The rows pass in order,
 * each with its group's aggregates after its own cells; the added columns are named and typed as
 * GROUP's are.
 *
 * Old gorpipe's GRANNO renders its aggregates its own way, not GROUP's: a median is the middle
 * value without averaging, {@code -lis} lists the values read rather than the cells, a standard
 * deviation is taken of the variance as computed, and {@code -set} and {@code -lis} stop at the
 * last value within {@code setLen} characters rather than cutting one.
 */
public record Granno(LogicalPlan input, BinMode mode, int binSize, List<AggSpec> aggs,
                     List<String> groupCols, int setLen, String sep) implements LogicalPlan {

    public Granno {
        aggs = List.copyOf(aggs);
        groupCols = List.copyOf(groupCols);
        if (mode == BinMode.NUMERIC && binSize <= 0) throw new IllegalArgumentException("Bin size must be positive");
    }

    @Override
    public Schema schema() {
        Schema in = input.schema();
        if (!in.genomicOrdered()) throw new IllegalArgumentException("GRANNO requires genomic-ordered input");
        List<Field> fields = new ArrayList<>(in.fields());
        for (AggSpec a : aggs) fields.add(new Field(a.outCol(), GroupWindow.resultType(a)));
        return new Schema(fields, true);
    }

    @Override
    public List<LogicalPlan> children() {
        return List.of(input);
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder("Granno(");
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

    /** Carries every row and column; reads the window, the -gc columns and each aggregate's column. */
    @Override
    public StepFlow flow(List<Schema> inputs) {
        Schema in = inputs.get(0);
        List<String> used = new ArrayList<>(Flows.genomicKey(in));
        used.addAll(groupCols);
        for (AggSpec a : aggs) {
            if (a.sourceCol() != null) used.add(a.sourceCol());
            if (a.fn() == AggFn.CDIST) used.addAll(Flows.names(in));
        }
        List<OutColumn> out = new ArrayList<>(Flows.carryAll(in, 0));
        for (AggSpec a : aggs) out.add(OutColumn.produced(a.outCol()));
        return new StepFlow("granno", toString(),
                List.of(new InputFlow(Flows.names(in), Flows.inInputOrder(in, used), List.of())), out,
                RowEffect.PRESERVED);
    }
}
