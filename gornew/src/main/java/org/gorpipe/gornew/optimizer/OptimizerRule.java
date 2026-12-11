package org.gorpipe.gornew.optimizer;

import org.gorpipe.gornew.logical.LogicalPlan;

public interface OptimizerRule {
    String name();

    LogicalPlan apply(LogicalPlan plan);
}
