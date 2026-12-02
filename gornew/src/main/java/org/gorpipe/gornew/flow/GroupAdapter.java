package org.gorpipe.gornew.flow;

import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.logical.AggFn;
import org.gorpipe.gornew.logical.AggSpec;
import org.gorpipe.gornew.logical.GroupWindow;
import org.gorpipe.gornew.logical.LogicalPlan;

import java.util.ArrayList;
import java.util.List;

/**
 * GROUP: rows collapse into new ones, so nothing is carried — even the key columns are values of
 * the new rows rather than an input column passed along.
 *
 * It reads Chrom and Pos for the window, the -gc columns for the key and each aggregate's source
 * column. -cdist counts distinct whole rows, so it reads all of them.
 */
final class GroupAdapter implements CommandAdapter {

    @Override
    public StepFlow flow(LogicalPlan step, List<Schema> inputs) {
        if (!(step instanceof GroupWindow g)) return OpaqueAdapter.INSTANCE.flow(step, inputs);
        Schema in = inputs.get(0);
        List<String> used = new ArrayList<>(Flows.genomicKey(in));
        used.addAll(g.groupCols());
        for (AggSpec a : g.aggs()) {
            if (a.sourceCol() != null) used.add(a.sourceCol());
            if (a.fn() == AggFn.CDIST) used.addAll(Flows.names(in));
        }
        List<OutColumn> out = new ArrayList<>();
        for (String name : Flows.names(g.schema())) out.add(OutColumn.produced(name));
        return new StepFlow("group", step.toString(),
                // Keys group as text, and -ic, -fc and -sc state how each aggregated column is
                // read, so nothing here depends on a type worked out from the data.
                List.of(new InputFlow(Flows.names(in), Flows.inInputOrder(in, used), List.of())), out,
                RowEffect.AGGREGATED);
    }
}
