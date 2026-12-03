package org.gorpipe.gornew.logical;

import org.gorpipe.gornew.flow.StepFlow;
import org.gorpipe.gornew.flow.InputFlow;
import org.gorpipe.gornew.flow.RowEffect;
import org.gorpipe.gornew.flow.Flows;
import org.gorpipe.gornew.api.Schema;

import java.util.List;

public record AtExtrema(LogicalPlan input, int binSize, String column, boolean isMax) implements LogicalPlan {

    @Override
    public Schema schema() {
        Schema s = input.schema();
        if (s.indexOf(column) < 0)
            throw new IllegalArgumentException("ATMAX/ATMIN: column not found: " + column);
        return s; // output schema unchanged
    }

    @Override
    public List<LogicalPlan> children() { return List.of(input); }

    @Override
    public String toString() {
        return (isMax ? "AtMax" : "AtMin") + "(bin=" + binSize + ", col=" + column + ")";
    }


    /** ATMAX and ATMIN: one row of each bin goes on, whole. Reads the position and the column, as a number. */
    @Override
    public StepFlow flow(List<Schema> inputs) {
        Schema in = inputs.get(0);
        List<String> used = new java.util.ArrayList<>(Flows.genomicKey(in));
        used.add(column());
        return new StepFlow(isMax() ? "atmax" : "atmin", toString(),
                List.of(new InputFlow(Flows.names(in), Flows.inInputOrder(in, used))),
                Flows.carryAll(in, 0), RowEffect.FILTERED);
    }
}
