package org.gorpipe.gornew.logical;

import org.gorpipe.gornew.api.Schema;

import java.util.List;

public record AtExtrema(LogicalPlan input, int binSize, String column, boolean isMax) implements LogicalPlan {

    @Override
    public Schema schema() {
        Schema s = input.schema();
        if (s.indexOf(column) < 0)
            throw new IllegalArgumentException("ATMAX/ATMIN: column not found: " + column);
        return s; // output schema unchanged
    }

    @Override
    public List<LogicalPlan> children() { return List.of(input); }

    @Override
    public String toString() {
        return (isMax ? "AtMax" : "AtMin") + "(bin=" + binSize + ", col=" + column + ")";
    }
}
