package org.gorpipe.gornew.flow;

import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.logical.Expressions;
import org.gorpipe.gornew.logical.Limit;
import org.gorpipe.gornew.logical.LogicalPlan;
import org.gorpipe.gornew.logical.Selection;

import java.util.ArrayList;
import java.util.List;

/**
 * WHERE and TOP: some rows go, every column of the rows that stay goes on untouched.
 *
 * They differ only in what they read — the columns of the predicate, or nothing at all.
 */
final class RowFilterAdapter implements CommandAdapter {

    @Override
    public StepFlow flow(LogicalPlan step, List<Schema> inputs) {
        Schema in = inputs.get(0);
        List<String> used = new ArrayList<>();
        if (step instanceof Selection s) {
            Expressions.collectColumns(s.predicate(), used);
        } else if (!(step instanceof Limit)) {
            return OpaqueAdapter.INSTANCE.flow(step, inputs);
        }
        return new StepFlow(CommandAdapters.commandOf(step), step.toString(),
                List.of(new InputFlow(Flows.names(in), Flows.inInputOrder(in, used))),
                Flows.carryAll(in, 0), RowEffect.FILTERED);
    }
}
