package org.gorpipe.gornew.flow;

import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.logical.Join;
import org.gorpipe.gornew.logical.LogicalPlan;

import java.util.ArrayList;
import java.util.List;

/**
 * JOIN -snpsnp: each left row paired with the right rows at its position. The left columns go on
 * whole, then the right side's columns after its Chrom and Pos; only the positions are read.
 */
final class JoinAdapter implements CommandAdapter {

    @Override
    public StepFlow flow(LogicalPlan step, List<Schema> inputs) {
        if (!(step instanceof Join)) return OpaqueAdapter.INSTANCE.flow(step, inputs);
        Schema left = inputs.get(0);
        Schema right = inputs.get(1);
        List<OutColumn> out = new ArrayList<>(Flows.carryAll(left, 0));
        for (int i = 2; i < right.size(); i++) {
            String name = right.field(i).name();
            out.add(OutColumn.carried(name, new ColumnRef(1, i, name)));
        }
        return new StepFlow("join", step.toString(),
                List.of(new InputFlow(Flows.names(left), Flows.genomicKey(left)),
                        new InputFlow(Flows.names(right), Flows.genomicKey(right))),
                out, RowEffect.PAIRED);
    }
}
