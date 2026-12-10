package org.gorpipe.gornew.logical;

import org.gorpipe.gornew.flow.StepFlow;
import org.gorpipe.gornew.api.Schema;

import java.util.List;

/**
 * A command gornew does not implement itself, run on old gorpipe.
 *
 * {@code header} is what old gorpipe said the command's output header is, when the parser could
 * ask it; without it the output is taken to be the input, which is right only for a command that
 * leaves the header alone. {@code why} is why gornew does not run it itself: every step the parser
 * hands to old gorpipe says, so that a plan shows it and the commands most often handed over can
 * be told apart from forms of native ones.
 */
public record OldCommand(LogicalPlan input, String commandName, String args, OldHeader header, Why why)
        implements LogicalPlan {

    /** Why a step runs on old gorpipe rather than natively. */
    public enum Why {
        /** gornew has no native implementation of the command. */
        NOT_NATIVE("no native implementation"),
        /** The command is native, but not with these arguments or options. */
        FORM_NOT_NATIVE("this form is not native"),
        /** Asked for, to compare a native command with old gorpipe's ({@code --as-old}). */
        AS_OLD("asked to run on old gorpipe"),
        /** Native, but the types the columns turned out to have make it answer otherwise. */
        TYPES_DIFFER("native typing would answer differently"),
        /** Native, but its output could not be worked out from the types known while parsing. */
        TYPES_UNKNOWN("types not known while parsing");

        private final String text;

        Why(String text) {
            this.text = text;
        }

        @Override
        public String toString() {
            return text;
        }
    }

    public OldCommand(LogicalPlan input, String commandName, String args, Why why) {
        this(input, commandName, args, null, why);
    }

    @Override
    public Schema schema() {
        Schema in = input.schema();
        return header == null ? in : header.schema(in);
    }

    @Override
    public List<LogicalPlan> children() { return List.of(input); }

    @Override
    public String toString() { return "OldCommand(" + commandName + " " + args + "; " + why + ")"; }


    /**
     * An old gorpipe command is described by what old gorpipe said of it when the query was
     * parsed, or by an adapter registered for it, or — knowing nothing — as reading everything.
     */
    @Override
    public StepFlow flow(List<Schema> inputs) {
        return org.gorpipe.gornew.flow.CommandAdapters.forOldCommand(this).flow(this, inputs);
    }
}
