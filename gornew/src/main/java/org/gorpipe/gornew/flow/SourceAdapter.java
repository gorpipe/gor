package org.gorpipe.gornew.flow;

import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.logical.LogicalPlan;
import org.gorpipe.gornew.logical.Scan;

import java.util.ArrayList;
import java.util.List;

/** GOR and PGOR: no input, and every column read from the file. */
final class SourceAdapter implements CommandAdapter {

    @Override
    public StepFlow flow(LogicalPlan step, List<Schema> inputs) {
        if (!(step instanceof Scan scan)) return OpaqueAdapter.INSTANCE.flow(step, inputs);
        List<OutColumn> out = new ArrayList<>();
        for (String name : Flows.names(scan.schema())) out.add(OutColumn.produced(name));
        return new StepFlow(CommandAdapters.commandOf(step), "gor " + scan.path(), List.of(), out,
                RowEffect.READ);
    }
}
