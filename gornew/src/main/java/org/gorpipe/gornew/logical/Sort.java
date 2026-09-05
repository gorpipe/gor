package org.gorpipe.gornew.logical;

import org.gorpipe.gornew.api.Schema;

import java.util.List;

public record Sort(LogicalPlan input) implements LogicalPlan {

    @Override
    public Schema schema() {
        // Sort preserves schema and declares the output is genomic-ordered.
        Schema in = input.schema();
        return new Schema(in.fields(), true);
    }

    @Override
    public List<LogicalPlan> children() {
        return List.of(input);
    }

    @Override
    public String toString() {
        return "Sort";
    }
}
