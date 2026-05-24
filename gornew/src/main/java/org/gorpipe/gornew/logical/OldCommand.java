package org.gorpipe.gornew.logical;

import org.gorpipe.gornew.api.Schema;

import java.util.List;

public record OldCommand(LogicalPlan input, String commandName, String args) implements LogicalPlan {

    @Override
    public Schema schema() {
        return input.schema(); // approximation
    }

    @Override
    public List<LogicalPlan> children() { return List.of(input); }

    @Override
    public String toString() { return "OldCommand(" + commandName + " " + args + ")"; }
}
