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

/**
 * SPLIT, as old gorpipe answers it: a row whose {@code columns} hold lists separated by
 * {@code separator} — a regular expression — gives a row for each item.
 *
 * With one column each item is trimmed, and a row whose cell holds one item goes on as it is. With
 * several, the row gives as many rows as its longest list, a shorter list's missing items being
 * {@code empty}, and items are not trimmed; a row whose text holds no {@code separator}, read as
 * plain text, goes on as it is — so a pattern that only matches as a pattern splits nothing.
 *
 * The columns keep their types: old gorpipe infers a split column's type again from what it
 * holds, and a split column is said to be of unknown type, so a step reading one as a number
 * runs as it would after any old command.
 */
public record Split(LogicalPlan input, List<String> columns, String separator, String empty)
        implements LogicalPlan {

    /** {@code columns} is kept as given, unmodifiable, so that a copy of the step has the same list. */
    public Split {
        columns = List.copyOf(columns);
    }

    @Override
    public Schema schema() {
        return input.schema();
    }

    @Override
    public List<LogicalPlan> children() {
        return List.of(input);
    }

    @Override
    public String toString() {
        return "Split(" + String.join(",", columns) + " by " + separator + ")";
    }

    /** Whether the row's text is tested for the separator before any column is split. */
    public boolean several() {
        return columns.size() > 1;
    }

    @Override
    public StepFlow flow(List<Schema> inputs) {
        Schema in = inputs.get(0);
        List<OutColumn> out = new ArrayList<>(in.size());
        for (int i = 0; i < in.size(); i++) {
            String name = in.field(i).name();
            boolean split = false;
            for (String c : columns) split |= c.equalsIgnoreCase(name);
            out.add(split ? OutColumn.unknown(name) : OutColumn.carried(name, new ColumnRef(0, i, name)));
        }
        // Several columns are split only if the row's text holds the separator anywhere, so then
        // every column is read.
        List<String> reads = several() ? Flows.names(in) : Flows.inInputOrder(in, columns);
        return new StepFlow("split", toString(), List.of(new InputFlow(Flows.names(in), reads)), out,
                RowEffect.UNKNOWN);
    }
}
