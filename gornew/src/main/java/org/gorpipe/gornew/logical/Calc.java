package org.gorpipe.gornew.logical;

import org.gorpipe.gornew.api.Field;
import org.gorpipe.gornew.api.Schema;

import java.util.ArrayList;
import java.util.List;

public record Calc(LogicalPlan input, String columnName, LogicalExpr expr) implements LogicalPlan {

    @Override
    public Schema schema() {
        Schema in = input.schema();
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
}
