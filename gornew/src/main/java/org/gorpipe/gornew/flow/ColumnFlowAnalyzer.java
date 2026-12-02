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
        Map<LogicalPlan, List<FlowColumn>> typed = new IdentityHashMap<>();
        List<LogicalPlan> order = new ArrayList<>();
        visit(root, flows, typed, order);
        return new PlanFlow(root, order, flows, typed);
    }

    /** Children first, so the steps come out in the order rows pass through them. */
    private static void visit(LogicalPlan node, Map<LogicalPlan, StepFlow> flows,
                              Map<LogicalPlan, List<FlowColumn>> typed, List<LogicalPlan> order) {
        if (flows.containsKey(node)) return;
        List<Schema> inputs = new ArrayList<>();
        for (LogicalPlan child : node.children()) {
            visit(child, flows, typed, order);
            inputs.add(child.schema());
        }
        String command = CommandAdapters.commandOf(node);
        StepFlow flow = CommandAdapters.forCommand(command).flow(node, inputs);
        flows.put(node, flow);
        typed.put(node, typeOut(node, flow, typed));
        order.add(node);
    }

    /**
     * The output's types, and whether each is declared.
     *
     * The adapters say what a step does with columns; whether a column's type is known follows
     * from that the same way for every step, so it is worked out here once. A source's columns are
     * as declared as the source says, except Chrom and Pos, whose types the GOR format fixes. A
     * column carried through is as declared as what it came from — every input of it, for a
     * MERGE. A column a step computed is known, since the step made it. A step nothing describes
     * vouches for nothing.
     */
    private static List<FlowColumn> typeOut(LogicalPlan node, StepFlow flow,
                                            Map<LogicalPlan, List<FlowColumn>> typed) {
        Schema schema = node.schema();
        List<FlowColumn> out = new ArrayList<>(flow.out().size());
        for (int j = 0; j < flow.out().size(); j++) {
            OutColumn c = flow.out().get(j);
            boolean declared = switch (c.origin()) {
                case CARRIED -> {
                    boolean all = true;
                    for (ColumnRef r : c.sources()) {
                        all &= declared(typed.get(node.children().get(r.input())), r.column());
                    }
                    yield all;
                }
                case PRODUCED -> node instanceof org.gorpipe.gornew.logical.Scan s
                        ? s.source().declaresTypes() || (j < 2 && schema.genomicOrdered())
                        : true;
                case UNKNOWN -> false;
            };
            out.add(new FlowColumn(c.name(), schema.field(j).type(), declared));
        }
        return out;
    }

    private static boolean declared(List<FlowColumn> header, String name) {
        for (FlowColumn f : header) if (f.name().equalsIgnoreCase(name)) return f.declared();
        return false;
    }
}
