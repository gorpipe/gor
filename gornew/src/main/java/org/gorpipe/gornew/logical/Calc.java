package org.gorpipe.gornew.logical;

import org.gorpipe.gornew.flow.StepFlow;
import org.gorpipe.gornew.flow.InputFlow;
import org.gorpipe.gornew.flow.RowEffect;
import org.gorpipe.gornew.flow.Flows;
import org.gorpipe.gornew.flow.OutColumn;
import org.gorpipe.gornew.api.Field;
import org.gorpipe.gornew.api.Schema;

import java.util.ArrayList;
import java.util.List;

public record Calc(LogicalPlan input, String columnName, LogicalExpr expr) implements LogicalPlan {

    @Override
    public Schema schema() {
        Schema in = input.schema();
        if (in.indexOf(columnName) >= 0) {
            // As old gorpipe refuses it: a header naming one column twice, in any case.
            StringBuilder header = new StringBuilder();
            for (Field f : in.fields()) header.append(f.name()).append('\t');
            throw new IllegalArgumentException("Error: Duplicate column name '" + columnName
                    + "' detected in header: " + header + columnName);
        }
        List<Field> fields = new ArrayList<>(in.fields());
        fields.add(new Field(columnName, expr.resolveType(in)));
        return new Schema(fields, in.genomicOrdered());
    }

    @Override
    public List<LogicalPlan> children() {
        return List.of(input);
    }

    @Override
    public String toString() {
        return "Calc(" + columnName + " = " + expr + ")";
    }


    /** CALC: every column on, plus one it computes from the columns its expression reads. */
    @Override
    public StepFlow flow(List<Schema> inputs) {
        Schema in = inputs.get(0);
        List<String> used = new ArrayList<>();
        Expressions.collectColumns(expr(), used);
        List<OutColumn> out = new ArrayList<>(Flows.carryAll(in, 0));
        out.add(OutColumn.produced(columnName()));
        return new StepFlow("calc", toString(),
                List.of(new InputFlow(Flows.names(in), Flows.inInputOrder(in, used))), out,
                RowEffect.PRESERVED);
    }
}
