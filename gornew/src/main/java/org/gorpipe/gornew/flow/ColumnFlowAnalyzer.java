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
        visit(root, flows, typed, order, new int[1]);
        return new PlanFlow(root, order, flows, typed);
    }

    /** Children first, so the steps come out in the order rows pass through them. */
    private static void visit(LogicalPlan node, Map<LogicalPlan, StepFlow> flows,
                              Map<LogicalPlan, List<FlowColumn>> typed, List<LogicalPlan> order,
                              int[] nextId) {
        if (flows.containsKey(node)) return;
        List<Schema> inputs = new ArrayList<>();
        for (LogicalPlan child : node.children()) {
            visit(child, flows, typed, order, nextId);
            inputs.add(child.schema());
        }
        StepFlow flow = CommandAdapters.forNode(node).flow(node, inputs);
        flows.put(node, flow);
        typed.put(node, typeOut(node, flow, typed, nextId));
        order.add(node);
    }

    /**
     * The output's ids and types, and whether each type is declared.
     *
     * The adapters say what a step does with columns; what follows for each column's identity and
     * type is the same for every step, so it is worked out here once.
     *
     * A column carried from one input column is that column: it keeps its id, and is as declared
     * as it was. A column carried from several — a MERGE, which takes each from whichever input
     * the row came from — is a new column, declared only if all of them are. A column a step
     * computed is new and known, since the step made it; a source's columns are as declared as
     * the source says, except Chrom and Pos, whose types the GOR format fixes. A step nothing
     * describes vouches for nothing: its columns are new and their types assumed.
     */
    private static List<FlowColumn> typeOut(LogicalPlan node, StepFlow flow,
                                            Map<LogicalPlan, List<FlowColumn>> typed, int[] nextId) {
        Schema schema = node.schema();
        List<FlowColumn> out = new ArrayList<>(flow.out().size());
        for (int j = 0; j < flow.out().size(); j++) {
            OutColumn c = flow.out().get(j);
            int id = -1;
            boolean declared = switch (c.origin()) {
                case CARRIED -> {
                    boolean all = true;
                    for (ColumnRef r : c.sources()) {
                        FlowColumn from = typed.get(node.children().get(r.input())).get(r.index());
                        all &= from.declared();
                        if (c.sources().size() == 1) id = from.id();
                    }
                    yield all;
                }
                case PRODUCED -> node instanceof org.gorpipe.gornew.logical.Scan s
                        ? s.source().declaresTypes() || (j < 2 && schema.genomicOrdered())
                        : true;
                case UNKNOWN -> false;
            };
            if (id < 0) id = nextId[0]++;
            out.add(new FlowColumn(id, c.name(), schema.field(j).type(), declared));
        }
        return out;
    }
}
