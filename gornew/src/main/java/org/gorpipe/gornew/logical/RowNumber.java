package org.gorpipe.gornew.logical;

import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.Field;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.flow.Flows;
import org.gorpipe.gornew.flow.InputFlow;
import org.gorpipe.gornew.flow.OutColumn;
import org.gorpipe.gornew.flow.RowEffect;
import org.gorpipe.gornew.flow.StepFlow;

import java.util.ArrayList;
import java.util.List;

/**
 * ROWNUM, as old gorpipe's RowNumAnalysis has it: a column {@code rownum} after the row's cells,
 * counting the rows from 1 — or, with {@code -gc}, counting each group's rows from 1, a group
 * being the rows whose {@code groupCols} cells are the same text. A PGOR partition counts its own
 * rows, as each of old gorpipe's partitions does.
 */
public record RowNumber(LogicalPlan input, List<String> groupCols) implements LogicalPlan {

    public static final String COLUMN = "rownum";

    public RowNumber {
        groupCols = List.copyOf(groupCols);
    }

    @Override
    public Schema schema() {
        Schema in = input.schema();
        List<Field> fields = new ArrayList<>(in.fields());
        fields.add(new Field(COLUMN, DataType.INT));
        return new Schema(fields, in.genomicOrdered());
    }

    @Override
    public List<LogicalPlan> children() {
        return List.of(input);
    }

    @Override
    public String toString() {
        return groupCols.isEmpty() ? "RowNumber" : "RowNumber(gc=" + groupCols + ")";
    }

    @Override
    public StepFlow flow(List<Schema> inputs) {
        Schema in = inputs.get(0);
        List<OutColumn> out = new ArrayList<>(Flows.carryAll(in, 0));
        out.add(OutColumn.produced(COLUMN));
        return new StepFlow("rownum", toString(),
                List.of(new InputFlow(Flows.names(in), Flows.inInputOrder(in, groupCols), List.of())), out,
                RowEffect.PRESERVED);
    }
}
