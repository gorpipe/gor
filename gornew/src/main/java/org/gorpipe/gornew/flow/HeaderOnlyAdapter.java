package org.gorpipe.gornew.flow;

import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.logical.LogicalPlan;

import java.util.ArrayList;
import java.util.List;

/**
 * An old gorpipe command that only renames columns — RENAME, PREFIX — as old gorpipe described
 * it when the query was parsed: it reads nothing, and hands on every column of its input, in
 * place, under the name it gave it. So the column keeps its identity, and whatever a later step
 * needs of it is traced back through the new name to the column it was.
 */
final class HeaderOnlyAdapter implements CommandAdapter {

    static final HeaderOnlyAdapter INSTANCE = new HeaderOnlyAdapter();

    @Override
    public StepFlow flow(LogicalPlan step, List<Schema> inputs) {
        Schema in = inputs.get(0);
        Schema out = step.schema();
        List<OutColumn> carried = new ArrayList<>(out.size());
        for (int i = 0; i < out.size(); i++) {
            carried.add(OutColumn.carried(out.field(i).name(),
                    new ColumnRef(0, i, in.field(i).name())));
        }
        return new StepFlow(CommandAdapters.commandOf(step), step.toString(),
                List.of(new InputFlow(Flows.names(in), List.of())), carried, RowEffect.PRESERVED);
    }
}
