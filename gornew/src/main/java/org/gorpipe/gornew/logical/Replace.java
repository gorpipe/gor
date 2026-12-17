package org.gorpipe.gornew.logical;

import org.gorpipe.gornew.api.Field;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.flow.Flows;
import org.gorpipe.gornew.flow.InputFlow;
import org.gorpipe.gornew.flow.OutColumn;
import org.gorpipe.gornew.flow.RowEffect;
import org.gorpipe.gornew.flow.StepFlow;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * REPLACE: each of the columns given its expression's value, worked out from the row as it came
 * in — so {@code replace L,M M,L} swaps them — under the column's own name and in its place, with
 * the type of the expression.
 *
 * @param columns the replaced columns, as the input names them
 * @param exprs   the expression of each, in the same order
 */
public record Replace(LogicalPlan input, List<String> columns, List<LogicalExpr> exprs) implements LogicalPlan {

    public Replace {
        columns = List.copyOf(columns);
        exprs = List.copyOf(exprs);
        if (columns.isEmpty() || columns.size() != exprs.size()) {
            throw new IllegalArgumentException("REPLACE needs an expression for each column");
        }
    }

    @Override
    public Schema schema() {
        Schema in = input.schema();
        List<Field> fields = new ArrayList<>(in.fields());
        for (int k = 0; k < columns.size(); k++) {
            int i = in.indexOf(columns.get(k));
            if (i < 0) throw new IllegalArgumentException("Unknown column '" + columns.get(k) + "'");
            fields.set(i, new Field(in.field(i).name(), exprs.get(k).resolveType(in)));
        }
        return new Schema(fields, in.genomicOrdered());
    }

    @Override
    public List<LogicalPlan> children() {
        return List.of(input);
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder("Replace(");
        for (int k = 0; k < columns.size(); k++) {
            if (k > 0) sb.append(", ");
            sb.append(columns.get(k)).append(" = ").append(exprs.get(k));
        }
        return sb.append(')').toString();
    }

    /**
     * Every column on, the replaced ones produced here. The replaced columns are read as well as
     * the expressions' columns: where they stand says where the values go.
     */
    @Override
    public StepFlow flow(List<Schema> inputs) {
        Schema in = inputs.get(0);
        Set<String> used = new LinkedHashSet<>(columns);
        for (LogicalExpr e : exprs) {
            List<String> read = new ArrayList<>();
            Expressions.collectColumns(e, read);
            used.addAll(read);
        }
        List<OutColumn> out = new ArrayList<>(Flows.carryAll(in, 0));
        for (String c : columns) {
            int i = in.indexOf(c);
            if (i < 0) throw new IllegalArgumentException("Unknown column '" + c + "'");
            out.set(i, OutColumn.produced(in.field(i).name()));
        }
        return new StepFlow("replace", toString(),
                List.of(new InputFlow(Flows.names(in), Flows.inInputOrder(in, used))), out,
                RowEffect.PRESERVED);
    }
}
