package org.gorpipe.gornew.flow;

import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.logical.LogicalPlan;

import java.util.ArrayList;
import java.util.List;

/**
 * The answer for a step nothing more specific knows about: it reads everything and its output
 * cannot be traced to its input.
 *
 * Deliberately the most pessimistic answer there is. A step described this way blocks every
 * optimization that would need to know better, which is the right outcome for a command — an old
 * gorpipe one, say — whose behaviour has not been described yet.
 */
final class OpaqueAdapter implements CommandAdapter {

    static final OpaqueAdapter INSTANCE = new OpaqueAdapter();

    @Override
    public StepFlow flow(LogicalPlan step, List<Schema> inputs) {
        List<InputFlow> in = new ArrayList<>(inputs.size());
        for (Schema s : inputs) in.add(new InputFlow(Flows.names(s), Flows.names(s)));
        List<OutColumn> out = new ArrayList<>();
        for (String name : Flows.names(step.schema())) out.add(OutColumn.unknown(name));
        return new StepFlow(CommandAdapters.commandOf(step), step.toString(), in, out,
                RowEffect.UNKNOWN);
    }
}
