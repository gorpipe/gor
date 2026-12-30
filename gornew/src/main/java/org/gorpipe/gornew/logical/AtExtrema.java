package org.gorpipe.gornew.logical;

import org.gorpipe.gornew.flow.StepFlow;
import org.gorpipe.gornew.flow.InputFlow;
import org.gorpipe.gornew.flow.RowEffect;
import org.gorpipe.gornew.flow.Flows;
import org.gorpipe.gornew.api.Schema;

import java.util.List;

/**
 * ATMAX and ATMIN: of each bin's rows, the one whose {@code column} is greatest or least goes on,
 * whole, as old gorpipe picks it.
 *
 * A bin is {@code binSize} positions of a chromosome ({@link BinMode#NUMERIC}), a chromosome
 * ({@link BinMode#CHROM}) or the whole input ({@link BinMode#GENOME}). The first row holds until
 * a later one is strictly better, or with {@code last} ({@code -last}) as good. The column is
 * read as a number, an empty cell NaN, which is never better and which nothing beats; with
 * {@code asText} ({@code -s}) it is compared as text. With {@code groupCols} ({@code -gc}) each
 * group of rows equal in those columns has its own extreme row in a bin, and a bin's rows go out
 * ordered by chromosome, position and then the rest of their text, as old gorpipe orders them.
 */
public record AtExtrema(LogicalPlan input, BinMode mode, int binSize, String column, boolean isMax,
                        boolean last, boolean asText, List<String> groupCols) implements LogicalPlan {

    public AtExtrema {
        groupCols = List.copyOf(groupCols);
    }

    public AtExtrema(LogicalPlan input, int binSize, String column, boolean isMax) {
        this(input, BinMode.NUMERIC, binSize, column, isMax, false, false, List.of());
    }

    @Override
    public Schema schema() {
        Schema s = input.schema();
        if (s.indexOf(column) < 0)
            throw new IllegalArgumentException("ATMAX/ATMIN: column not found: " + column);
        for (String g : groupCols) {
            if (s.indexOf(g) < 0) throw new IllegalArgumentException("ATMAX/ATMIN: column not found: " + g);
        }
        return s; // output schema unchanged
    }

    @Override
    public List<LogicalPlan> children() { return List.of(input); }

    @Override
    public String toString() {
        String bins = mode == BinMode.NUMERIC ? String.valueOf(binSize) : mode.name().toLowerCase();
        return (isMax ? "AtMax" : "AtMin") + "(bin=" + bins + ", col=" + column
                + (last ? ", last" : "") + (asText ? ", text" : "")
                + (groupCols.isEmpty() ? "" : ", gc=" + groupCols) + ")";
    }

    /**
     * One row of each bin, or of each group in it, goes on, whole. Reads the position and the
     * column, as a number unless {@code -s}, and the group columns; with groups, every column, since
     * a bin's rows at the same position are ordered by the rest of their text.
     */
    @Override
    public StepFlow flow(List<Schema> inputs) {
        Schema in = inputs.get(0);
        java.util.Set<String> used = new java.util.LinkedHashSet<>(Flows.genomicKey(in));
        java.util.Set<String> numeric = new java.util.LinkedHashSet<>(Flows.genomicKey(in));
        used.add(in.field(in.indexOf(column)).name());
        if (!asText) numeric.add(in.field(in.indexOf(column)).name());
        if (!groupCols.isEmpty()) used.addAll(Flows.names(in));
        return new StepFlow(isMax ? "atmax" : "atmin", toString(),
                List.of(new InputFlow(Flows.names(in), Flows.inInputOrder(in, used),
                        Flows.inInputOrder(in, numeric))),
                Flows.carryAll(in, 0), RowEffect.FILTERED);
    }
}
