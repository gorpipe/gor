package org.gorpipe.gornew.flow;

import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.logical.LogicalPlan;

import java.util.List;

/**
 * Says what one kind of command does with columns.
 *
 * The commands themselves are not asked to know: an operator is written to process rows, and
 * teaching each one to describe itself would spread one concern across all of them. An adapter
 * reads the step as the parser produced it — its arguments, its expressions — and answers for it.
 * Commands of the same shape share one; WHERE and TOP are the same filter as far as columns go,
 * and differ only in what they read.
 *
 * An adapter handed a step it does not recognise should defer to {@link OpaqueAdapter} rather
 * than guess: an answer that under-reports what a step reads lets an optimization drop a column
 * the step needs.
 */
@FunctionalInterface
public interface CommandAdapter {

    /**
     * @param step   the step as planned
     * @param inputs the schema arriving on each of its inputs, in {@code step.children()} order
     */
    StepFlow flow(LogicalPlan step, List<Schema> inputs);
}
