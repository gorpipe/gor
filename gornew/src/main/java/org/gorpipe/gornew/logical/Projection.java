package org.gorpipe.gornew.logical;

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
}
