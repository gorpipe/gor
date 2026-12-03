package org.gorpipe.gornew.flow;

import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.logical.LogicalPlan;
import org.gorpipe.gornew.logical.Merge;

import java.util.ArrayList;
import java.util.List;

/**
 * MERGE: two inputs interleaved by position, laid out to the left's columns followed by the
 * right's extra ones. Each output column is the matching column of whichever input the row came
 * from, so it has as sources those of the two that have it. Every column of both inputs is read:
 * a tie in position is broken on the rest of the rows' text, as old gorpipe does.
 */
final class MergeAdapter implements CommandAdapter {

    @Override
    public StepFlow flow(LogicalPlan step, List<Schema> inputs) {
        if (!(step instanceof Merge m)) return OpaqueAdapter.INSTANCE.flow(step, inputs);
        Schema left = inputs.get(0);
        Schema right = inputs.get(1);
        Schema merged = new Merge(m.left(), m.right()).schema();
        int[] leftAt = Merge.layout(merged, left);
        int[] rightAt = Merge.layout(merged, right);
        List<OutColumn> out = new ArrayList<>(merged.size());
        for (int j = 0; j < merged.size(); j++) {
            String name = merged.field(j).name();
            List<ColumnRef> sources = new ArrayList<>(2);
            if (leftAt[j] >= 0) sources.add(new ColumnRef(0, leftAt[j], left.field(leftAt[j]).name()));
            if (rightAt[j] >= 0) sources.add(new ColumnRef(1, rightAt[j], right.field(rightAt[j]).name()));
            out.add(OutColumn.carried(name, sources.toArray(new ColumnRef[0])));
        }
        return new StepFlow("merge", step.toString(),
                List.of(new InputFlow(Flows.names(left), Flows.names(left), Flows.genomicKey(left)),
                        new InputFlow(Flows.names(right), Flows.names(right), Flows.genomicKey(right))),
                out, RowEffect.COMBINED);
    }
}
