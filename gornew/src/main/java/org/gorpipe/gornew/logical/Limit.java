package org.gorpipe.gornew.logical;

import org.gorpipe.gornew.flow.StepFlow;
import org.gorpipe.gornew.flow.InputFlow;
import org.gorpipe.gornew.flow.RowEffect;
import org.gorpipe.gornew.flow.Flows;
import org.gorpipe.gornew.api.Schema;

import java.util.List;

public record Limit(LogicalPlan input, long n) implements LogicalPlan {

    @Override
    public Schema schema() {
        return input.schema();
    }

    @Override
    public List<LogicalPlan> children() {
        return List.of(input);
    }

    @Override
    public String toString() {
        return "Limit(" + n + ")";
    }


    /** TOP: the first rows go on untouched; nothing is read. */
    @Override
    public StepFlow flow(List<Schema> inputs) {
        Schema in = inputs.get(0);
        return new StepFlow("top", toString(), List.of(new InputFlow(Flows.names(in), List.of())),
                Flows.carryAll(in, 0), RowEffect.FILTERED);
    }
}
