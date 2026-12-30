package org.gorpipe.gornew.logical;

import org.gorpipe.gornew.flow.StepFlow;
import org.gorpipe.gornew.flow.InputFlow;
import org.gorpipe.gornew.flow.RowEffect;
import org.gorpipe.gornew.flow.Flows;
import java.util.ArrayList;
import org.gorpipe.gornew.api.Schema;

import java.util.List;

public record Selection(LogicalPlan input, LogicalExpr predicate) implements LogicalPlan {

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
        return "Selection(" + predicate + ")";
    }


    /** WHERE: some rows go; every column of the rows that stay goes on untouched. Reads the predicate's columns. */
    @Override
    public StepFlow flow(List<Schema> inputs) {
        Schema in = inputs.get(0);
        List<String> used = new ArrayList<>();
        Expressions.collectColumns(predicate(), used);
        return new StepFlow("where", toString(),
                List.of(new InputFlow(Flows.names(in), Flows.inInputOrder(in, used))),
                Flows.carryAll(in, 0), RowEffect.FILTERED);
    }
}
