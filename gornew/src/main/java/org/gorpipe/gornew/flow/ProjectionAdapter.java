package org.gorpipe.gornew.flow;

import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.logical.LogicalPlan;
import org.gorpipe.gornew.logical.Projection;

import java.util.ArrayList;
import java.util.List;

/** SELECT: chooses columns and reads none of them. */
final class ProjectionAdapter implements CommandAdapter {

    @Override
    public StepFlow flow(LogicalPlan step, List<Schema> inputs) {
        if (!(step instanceof Projection p)) return OpaqueAdapter.INSTANCE.flow(step, inputs);
        Schema in = inputs.get(0);
        List<OutColumn> out = new ArrayList<>();
        for (String requested : p.columns()) {
            int i = in.indexOf(requested);
            if (i < 0) throw new IllegalArgumentException("Unknown column '" + requested + "'");
            String name = in.field(i).name();
            out.add(OutColumn.carried(name, new ColumnRef(0, i, name)));
        }
        return new StepFlow("select", step.toString(),
                List.of(new InputFlow(Flows.names(in), List.of())), out, RowEffect.PRESERVED);
    }
}
