package org.gorpipe.gornew.logical;

import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.flow.Flows;
import org.gorpipe.gornew.flow.InputFlow;
import org.gorpipe.gornew.flow.RowEffect;
import org.gorpipe.gornew.flow.StepFlow;

import java.util.List;

/**
 * THROWIF: every row goes on untouched until one meets the condition, and then the query fails
 * with {@code message} — old gorpipe's {@code Gor throw on: <condition>} when none is given — and
 * the header and that row. {@code retriable} marks the failure as one the query may be run again
 * for.
 *
 * It reads only its condition's columns, so a column nothing after it reads may be dropped before
 * it, and the row its failure shows is then the columns that reach it. It is a step a filter is
 * never moved across: a WHERE after it must not keep a row from it.
 *
 * @param source the condition as written, for the default message
 */
public record ThrowIf(LogicalPlan input, LogicalExpr predicate, String message, boolean retriable,
                      String source) implements LogicalPlan {

    @Override
    public Schema schema() {
        return input.schema();
    }

    @Override
    public List<LogicalPlan> children() {
        return List.of(input);
    }

    /** What the query fails with: the message given, or old gorpipe's for the condition. */
    public String errorMessage() {
        return message != null ? message : "Gor throw on: " + source;
    }

    @Override
    public String toString() {
        return "ThrowIf(" + predicate + ")";
    }

    @Override
    public StepFlow flow(List<Schema> inputs) {
        Schema in = inputs.get(0);
        List<String> used = new java.util.ArrayList<>();
        Expressions.collectColumns(predicate(), used);
        return new StepFlow("throwif", toString(),
                List.of(new InputFlow(Flows.names(in), Flows.inInputOrder(in, used))),
                Flows.carryAll(in, 0), RowEffect.PRESERVED);
    }
}
