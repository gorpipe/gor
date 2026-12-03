package org.gorpipe.gornew.logical;

import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.flow.ColumnRef;
import org.gorpipe.gornew.flow.Flows;
import org.gorpipe.gornew.flow.InputFlow;
import org.gorpipe.gornew.flow.OutColumn;
import org.gorpipe.gornew.flow.RowEffect;
import org.gorpipe.gornew.flow.StepFlow;

import java.util.ArrayList;
import java.util.List;

/** What the joins have in common, as far as columns go. */
final class Joins {

    private Joins() {}

    /**
     * The left columns whole, then the right's after its Chrom and Pos; the positions read on
     * both sides, and with {@code rightAlt} the right side's fourth column too.
     */
    static StepFlow flow(String command, String step, List<Schema> inputs, boolean rightAlt) {
        Schema left = inputs.get(0);
        Schema right = inputs.get(1);
        List<OutColumn> out = new ArrayList<>(Flows.carryAll(left, 0));
        for (int i = 2; i < right.size(); i++) {
            String name = right.field(i).name();
            out.add(OutColumn.carried(name, new ColumnRef(1, i, name)));
        }
        List<String> rightUsed = new ArrayList<>(Flows.genomicKey(right));
        if (rightAlt && right.size() > 3) rightUsed.add(right.field(3).name());
        return new StepFlow(command, step,
                List.of(new InputFlow(Flows.names(left), Flows.genomicKey(left)),
                        new InputFlow(Flows.names(right), rightUsed, Flows.genomicKey(right))),
                out, RowEffect.PAIRED);
    }
}
