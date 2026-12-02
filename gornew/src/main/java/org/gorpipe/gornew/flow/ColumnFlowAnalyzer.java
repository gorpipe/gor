package org.gorpipe.gornew.flow;

import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.logical.LogicalPlan;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * Works out, for every step of a plan, the columns in, the columns read and the columns out.
 *
 * Run it on the plan as it stands: before optimizing, to decide what can be pruned, and after, to
 * describe what will actually run. The answers come from each command's adapter and are never
 * stored on the plan, since rules and macros keep reshaping it.
 */
public final class ColumnFlowAnalyzer {

    private ColumnFlowAnalyzer() {}

    public static PlanFlow analyze(LogicalPlan root) {
        Map<LogicalPlan, StepFlow> flows = new IdentityHashMap<>();
        List<LogicalPlan> order = new ArrayList<>();
        visit(root, flows, order);
        return new PlanFlow(root, order, flows);
    }

    /** Children first, so the steps come out in the order rows pass through them. */
    private static void visit(LogicalPlan node, Map<LogicalPlan, StepFlow> flows,
                              List<LogicalPlan> order) {
        if (flows.containsKey(node)) return;
        List<Schema> inputs = new ArrayList<>();
        for (LogicalPlan child : node.children()) {
            visit(child, flows, order);
            inputs.add(child.schema());
        }
        String command = CommandAdapters.commandOf(node);
        flows.put(node, CommandAdapters.forCommand(command).flow(node, inputs));
        order.add(node);
    }
}
