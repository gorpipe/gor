package org.gorpipe.gornew.logical;

import org.gorpipe.gornew.flow.StepFlow;
import org.gorpipe.gornew.flow.InputFlow;
import org.gorpipe.gornew.flow.RowEffect;
import org.gorpipe.gornew.flow.Flows;
import org.gorpipe.gornew.api.Schema;

import java.util.List;

public record Write(LogicalPlan input, String path) implements LogicalPlan {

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
        return "Write(" + path + ")";
    }


    /** WRITE: every column read, to be written out; no rows go on. */
    @Override
    public StepFlow flow(List<Schema> inputs) {
        Schema in = inputs.get(0);
        return new StepFlow("write", toString(), List.of(new InputFlow(Flows.names(in), Flows.names(in), List.of())),
                Flows.carryAll(in, 0), RowEffect.FILTERED);
    }
}
