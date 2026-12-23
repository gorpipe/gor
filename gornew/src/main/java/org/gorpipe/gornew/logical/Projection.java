package org.gorpipe.gornew.logical;

import org.gorpipe.gornew.flow.StepFlow;
import org.gorpipe.gornew.flow.InputFlow;
import org.gorpipe.gornew.flow.RowEffect;
import org.gorpipe.gornew.flow.Flows;
import org.gorpipe.gornew.flow.OutColumn;
import org.gorpipe.gornew.flow.ColumnRef;
import java.util.ArrayList;
import org.gorpipe.gornew.api.Schema;

import java.util.List;

public record Projection(LogicalPlan input, List<String> columns) implements LogicalPlan {

    public Projection {
        columns = List.copyOf(columns);
    }

    @Override
    public Schema schema() {
        Schema s = input.schema();
        int[] cols = new int[columns.size()];
        for (int i = 0; i < cols.length; i++) {
            cols[i] = s.indexOf(columns.get(i));
            if (cols[i] < 0) {
                throw new IllegalArgumentException("Unknown column '" + columns.get(i) + "'");
            }
        }
        return s.project(cols);
    }

    @Override
    public List<LogicalPlan> children() {
        return List.of(input);
    }

    @Override
    public String toString() {
        return "Projection(" + String.join(",", columns) + ")";
    }


    /** SELECT: chooses columns and reads none of them. */
    @Override
    public StepFlow flow(List<Schema> inputs) {
        Schema in = inputs.get(0);
        List<OutColumn> out = new ArrayList<>();
        for (String requested : columns()) {
            int i = in.indexOf(requested);
            if (i < 0) throw new IllegalArgumentException("Unknown column '" + requested + "'");
            String name = in.field(i).name();
            out.add(OutColumn.carried(name, new ColumnRef(0, i, name)));
        }
        return new StepFlow("select", toString(),
                List.of(new InputFlow(Flows.names(in), List.of())), out, RowEffect.PRESERVED);
    }
}
