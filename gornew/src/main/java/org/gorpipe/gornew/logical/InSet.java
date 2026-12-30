package org.gorpipe.gornew.logical;

import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.Field;
import org.gorpipe.gornew.api.Schema;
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
 * INSET of a text file, as old gorpipe's MapLookup answers it when asked for a set: each row's
 * {@code keyCols}, joined by tabs, looked for among the file's lines by their first
 * {@code keyCols.size()} cells. A row whose key is there is kept, and one whose key is not is
 * dropped — the other way about with {@code negate}. With {@code column} set (INSET -b) every row
 * is kept, and the column {@code column} added, 1 where it would have been kept and 0 where not.
 *
 * @param table the file's lines by key, read once when first asked for, and shared by every copy
 *              of the step — PGOR's per-chromosome plans among them
 */
public record InSet(LogicalPlan input, String file, List<String> keyCols, boolean negate,
                    String column, boolean caseInsensitive, Supplier<?> table) implements LogicalPlan {

    public InSet {
        keyCols = List.copyOf(keyCols);
    }

    @Override
    public Schema schema() {
        Schema in = input.schema();
        if (column == null) return in;
        List<Field> fields = new ArrayList<>(in.fields());
        fields.add(new Field(column, DataType.INT));
        return new Schema(fields, in.genomicOrdered());
    }

    @Override
    public List<LogicalPlan> children() {
        return List.of(input);
    }

    @Override
    public String toString() {
        return "InSet(" + String.join(",", keyCols) + (negate ? " not" : "") + " in "
                + Path.of(file).getFileName() + (column != null ? " as " + column : "") + ")";
    }

    @Override
    public StepFlow flow(List<Schema> inputs) {
        Schema in = inputs.get(0);
        List<OutColumn> out = new ArrayList<>(Flows.carryAll(in, 0));
        if (column != null) out.add(OutColumn.produced(column));
        return new StepFlow("inset", toString(),
                List.of(new InputFlow(Flows.names(in), Flows.inInputOrder(in, keyCols))), out,
                column != null ? RowEffect.PRESERVED : RowEffect.FILTERED);
    }
}
