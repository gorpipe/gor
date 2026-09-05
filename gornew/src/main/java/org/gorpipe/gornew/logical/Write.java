package org.gorpipe.gornew.logical;

import org.gorpipe.gornew.api.Schema;

import java.util.List;

public record Write(LogicalPlan input, String path) implements LogicalPlan {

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
        return "Write(" + path + ")";
    }
}
