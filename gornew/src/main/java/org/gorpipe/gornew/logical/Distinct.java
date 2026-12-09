package org.gorpipe.gornew.logical;

import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.flow.Flows;
import org.gorpipe.gornew.flow.InputFlow;
import org.gorpipe.gornew.flow.RowEffect;
import org.gorpipe.gornew.flow.StepFlow;

import java.util.List;

/**
 * DISTINCT: the rows whose text has not already been seen at their position.
 *
 * Old gorpipe keeps the rows of one chromosome and position, distinct by their whole text, in the
 * order first seen, and passes them on when the position changes. Since a row's first occurrence
 * is where it stays, that is the input with each repeat dropped — a filter. Input that is not
 * ordered by position, NOR, is one position throughout, so a repeat anywhere is dropped.
 */
public record Distinct(LogicalPlan input) implements LogicalPlan {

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
        return "Distinct";
    }

    /** Every cell is read, to compare rows by their text; the rows that go on are untouched. */
    @Override
    public StepFlow flow(List<Schema> inputs) {
        Schema in = inputs.get(0);
        return new StepFlow("distinct", toString(),
                List.of(new InputFlow(Flows.names(in), Flows.names(in), List.of())),
                Flows.carryAll(in, 0), RowEffect.FILTERED);
    }
}
