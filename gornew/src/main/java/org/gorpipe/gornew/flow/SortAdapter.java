package org.gorpipe.gornew.flow;

import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.logical.LogicalPlan;
import org.gorpipe.gornew.logical.Sort;
import org.gorpipe.gornew.logical.SortCol;

import java.util.ArrayList;
import java.util.List;

/**
 * SORT: every row on, in a new order.
 *
 * What it reads is less obvious than it looks. Chrom and Pos always; then the -c columns, or —
 * without -c — every remaining column, since ties on position are broken by comparing the rest
 * of the row as text.
 */
final class SortAdapter implements CommandAdapter {

    @Override
    public StepFlow flow(LogicalPlan step, List<Schema> inputs) {
        if (!(step instanceof Sort s)) return OpaqueAdapter.INSTANCE.flow(step, inputs);
        Schema in = inputs.get(0);
        List<String> used = new ArrayList<>(Flows.genomicKey(in));
        List<String> numeric = new ArrayList<>();
        if (s.cols().isEmpty()) {
            used.addAll(Flows.names(in));
        } else {
            for (SortCol col : s.cols()) {
                used.add(col.name());
                // Only a :n column is compared as a number; the rest compare as text.
                if (col.numeric()) numeric.add(col.name());
            }
        }
        return new StepFlow("sort", step.toString(),
                List.of(new InputFlow(Flows.names(in), Flows.inInputOrder(in, used),
                        Flows.inInputOrder(in, numeric))),
                Flows.carryAll(in, 0), RowEffect.REORDERED);
    }
}
