package org.gorpipe.gornew.logical;

import org.gorpipe.gornew.flow.StepFlow;
import org.gorpipe.gornew.api.Schema;

import java.util.List;

/**
 * A command gornew does not implement itself, run on old gorpipe.
 *
 * {@code header} is what old gorpipe said the command's output header is, when the parser could
 * ask it; without it the output is taken to be the input, which is right only for a command that
 * leaves the header alone.
 */
public record OldCommand(LogicalPlan input, String commandName, String args, OldHeader header)
        implements LogicalPlan {

    public OldCommand(LogicalPlan input, String commandName, String args) {
        this(input, commandName, args, null);
    }

    @Override
    public Schema schema() {
        Schema in = input.schema();
        return header == null ? in : header.schema(in);
    }

    @Override
    public List<LogicalPlan> children() { return List.of(input); }

    @Override
    public String toString() { return "OldCommand(" + commandName + " " + args + ")"; }


    /**
     * An old gorpipe command is described by what old gorpipe said of it when the query was
     * parsed, or by an adapter registered for it, or — knowing nothing — as reading everything.
     */
    @Override
    public StepFlow flow(List<Schema> inputs) {
        return org.gorpipe.gornew.flow.CommandAdapters.forOldCommand(this).flow(this, inputs);
    }
}
