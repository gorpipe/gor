package org.gorpipe.gornew.macros;

import org.gorpipe.gornew.logical.LogicalPlan;

/**
 * Macro transforms a LogicalPlan produced by a source-command into another LogicalPlan.
 *
 * Slice 4 ships the hook with PGOR/PARTGOR stubs. Real partitioning/parallel rewrite lands in slice 5.
 */
public interface Macro {
    String name();

    LogicalPlan apply(LogicalPlan input);
}
