package org.gorpipe.gornew.flow;

import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.logical.LogicalPlan;
import org.gorpipe.gornew.logical.Merge;

import java.util.ArrayList;
import java.util.List;

/**
 * MERGE: two inputs of the same shape interleaved by position. Each output column is the
 * matching column of whichever input the row came from, so it has both as its sources; only
 * Chrom and Pos are read, to decide the order.
 */
final class MergeAdapter implements CommandAdapter {

    @Override
    public StepFlow flow(LogicalPlan step, List<Schema> inputs) {
        if (!(step instanceof Merge)) return OpaqueAdapter.INSTANCE.flow(step, inputs);
        Schema left = inputs.get(0);
        Schema right = inputs.get(1);
        List<OutColumn> out = new ArrayList<>(left.size());
        for (int i = 0; i < left.size(); i++) {
            String name = left.field(i).name();
            out.add(OutColumn.carried(name, new ColumnRef(0, i, name),
                    new ColumnRef(1, i, right.field(i).name())));
        }
        return new StepFlow("merge", step.toString(),
                List.of(new InputFlow(Flows.names(left), Flows.genomicKey(left)),
                        new InputFlow(Flows.names(right), Flows.genomicKey(right))),
                out, RowEffect.COMBINED);
    }
}
