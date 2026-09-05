package org.gorpipe.gornew.optimizer;

import org.gorpipe.gornew.logical.LogicalPlan;

import java.util.List;

public final class Optimizer {
    private final List<OptimizerRule> rules;

    public Optimizer(List<OptimizerRule> rules) {
        this.rules = List.copyOf(rules);
    }

    public static Optimizer defaults() {
        return new Optimizer(List.of(
                new PredicatePushdownRule(),
                new ProjectionPushdownRule()
        ));
    }

    public LogicalPlan optimize(LogicalPlan plan) {
        LogicalPlan out = plan;
        for (OptimizerRule r : rules) {
            out = r.apply(out);
        }
        return out;
    }
}
