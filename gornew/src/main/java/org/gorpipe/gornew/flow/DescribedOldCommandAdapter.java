package org.gorpipe.gornew.flow;

import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.logical.LogicalPlan;
import org.gorpipe.gornew.logical.OldCommand;
import org.gorpipe.gornew.logical.OldHeader;

import java.util.ArrayList;
import java.util.List;

/**
 * An old gorpipe command whose columns were described when the query was parsed — which input
 * column each output column copies, and which it reads (see {@link OldHeader}).
 *
 * It reads what it was said to read, and on a genomic input the position as well, since old
 * gorpipe takes every row's Chrom and Pos. A copied column is carried, keeping its identity; a
 * column the command makes, or one copied from an input column the optimizer has since dropped,
 * is unknown. Nothing is claimed about the rows.
 */
final class DescribedOldCommandAdapter implements CommandAdapter {

    static final DescribedOldCommandAdapter INSTANCE = new DescribedOldCommandAdapter();

    @Override
    public StepFlow flow(LogicalPlan step, List<Schema> inputs) {
        OldHeader h = ((OldCommand) step).header();
        Schema in = inputs.get(0);
        List<String> names = Flows.names(in);
        List<String> used = new ArrayList<>();
        for (int i = 0; i < in.size(); i++) {
            String n = names.get(i);
            boolean position = i < 2 && in.genomicOrdered();
            if (position || h.reads() == null || h.reads().contains(n)) used.add(n);
        }
        boolean[] taken = new boolean[in.size()];
        List<OutColumn> out = new ArrayList<>(h.out().size());
        for (int j = 0; j < h.out().size(); j++) {
            String name = h.out().get(j);
            String source = h.from().get(j);
            int k = -1;
            if (source != null) {
                for (int i = 0; i < names.size() && k < 0; i++) {
                    if (!taken[i] && names.get(i).equals(source)) k = i;
                }
            }
            if (k < 0) {
                out.add(OutColumn.unknown(name));
            } else {
                taken[k] = true;
                out.add(OutColumn.carried(name, new ColumnRef(0, k, source)));
            }
        }
        return new StepFlow(CommandAdapters.commandOf(step), step.toString(),
                List.of(new InputFlow(names, used)), out, switch (h.rows()) {
                    case PRESERVED -> RowEffect.PRESERVED;
                    case FILTERED -> RowEffect.FILTERED;
                    case UNKNOWN -> RowEffect.UNKNOWN;
                });
    }
}
