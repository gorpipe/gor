package org.gorpipe.gornew.logical;

import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.Field;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.flow.ColumnRef;
import org.gorpipe.gornew.flow.Flows;
import org.gorpipe.gornew.flow.InputFlow;
import org.gorpipe.gornew.flow.OutColumn;
import org.gorpipe.gornew.flow.RowEffect;
import org.gorpipe.gornew.flow.StepFlow;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * MAP of a text file, as old gorpipe's MapLookup answers it: each row's {@code keyCols}, joined by
 * tabs, looked up among the file's lines by their first {@code keyCols.size()} cells, and the
 * line's {@code outIdx} cells added as the columns {@code outNames}. A key on several lines has
 * their values joined by commas, column by column. A row whose key is not there gets
 * {@code missing} in every added column, or is dropped when there is none.
 *
 * The added columns are text, and their type is old gorpipe's to infer, as for a column an old
 * command makes: a step that reads one as a number runs on old gorpipe.
 *
 * MULTIMAP ({@code multi}) is the same but for a key on several lines, which gives a row for each,
 * in the file's order, rather than one row with the values joined.
 *
 * @param table the file's lines by key, read once when first asked for, and shared by every copy
 *              of the step — PGOR's per-chromosome plans among them
 */
public record MapLookup(LogicalPlan input, String file, List<String> keyCols, List<String> outNames,
                        int[] outIdx, String missing, boolean caseInsensitive,
                        Supplier<?> table, boolean multi) implements LogicalPlan {

    @Override
    public Schema schema() {
        Schema in = input.schema();
        List<Field> fields = new ArrayList<>(in.fields());
        for (String n : outNames) fields.add(new Field(n, DataType.STRING));
        return new Schema(fields, in.genomicOrdered());
    }

    @Override
    public List<LogicalPlan> children() {
        return List.of(input);
    }

    @Override
    public String toString() {
        return (multi ? "MultiMapLookup(" : "MapLookup(") + String.join(",", keyCols) + " in "
                + Path.of(file).getFileName() + ")";
    }

    @Override
    public StepFlow flow(List<Schema> inputs) {
        Schema in = inputs.get(0);
        List<OutColumn> out = new ArrayList<>(Flows.carryAll(in, 0));
        for (String n : outNames) out.add(OutColumn.unknown(n));
        return new StepFlow(multi ? "multimap" : "map", toString(),
                List.of(new InputFlow(Flows.names(in), Flows.inInputOrder(in, keyCols))), out,
                multi ? RowEffect.PAIRED : missing != null ? RowEffect.PRESERVED : RowEffect.FILTERED);
    }
}
