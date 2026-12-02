package org.gorpipe.gornew.flow;

import org.gorpipe.gornew.logical.LogicalPlan;
import org.gorpipe.gornew.logical.Scan;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * The column flow of a whole plan: one {@link StepFlow} per step, and what follows from reading
 * them together.
 */
public final class PlanFlow {

    private final LogicalPlan root;
    private final List<LogicalPlan> order;
    private final Map<LogicalPlan, StepFlow> flows;

    PlanFlow(LogicalPlan root, List<LogicalPlan> order, Map<LogicalPlan, StepFlow> flows) {
        this.root = root;
        this.order = List.copyOf(order);
        this.flows = flows;
    }

    /** The steps, in the order rows pass through them — sources first. */
    public List<LogicalPlan> steps() {
        return order;
    }

    public StepFlow of(LogicalPlan step) {
        StepFlow f = flows.get(step);
        if (f == null) throw new IllegalArgumentException("Not a step of this plan: " + step);
        return f;
    }

    /**
     * For every step, the columns of its output that something after it actually needs.
     *
     * Worked backwards from the end, where every column of the result is needed. A step needs
     * from its input whatever it reads, plus the input columns behind any output column that is
     * needed and that it only passes on. A column nobody downstream reads and nobody hands on to
     * the result is not needed, however early it appears — which is what lets a scan skip it.
     */
    public Map<LogicalPlan, List<String>> liveColumns() {
        Map<LogicalPlan, Set<String>> live = new IdentityHashMap<>();
        live.put(root, names(of(root).outNames()));
        for (int i = order.size() - 1; i >= 0; i--) {
            LogicalPlan step = order.get(i);
            StepFlow flow = of(step);
            Set<String> needed = live.getOrDefault(step, names(List.of()));
            List<LogicalPlan> children = step.children();
            for (int input = 0; input < children.size(); input++) {
                Set<String> want = names(flow.inputs().get(input).used());
                for (OutColumn c : flow.out()) {
                    if (!needed.contains(c.name()) || c.origin() != OutColumn.Origin.CARRIED) continue;
                    for (ColumnRef r : c.sources()) if (r.input() == input) want.add(r.column());
                }
                live.computeIfAbsent(children.get(input), k -> names(List.of())).addAll(want);
            }
        }
        Map<LogicalPlan, List<String>> result = new IdentityHashMap<>();
        for (LogicalPlan step : order) {
            Set<String> needed = live.getOrDefault(step, names(List.of()));
            if (step instanceof Scan s && s.pushedFilter() != null) {
                // A filter the optimizer moved into the source is held as the source's own query
                // text, not as an expression, so which columns it reads is not known here. The
                // source keeps every column rather than risk dropping one the filter needs.
                needed = names(of(step).outNames());
            }
            List<String> inOrder = new ArrayList<>();
            for (String name : of(step).outNames()) if (needed.contains(name)) inOrder.add(name);
            result.put(step, inOrder);
        }
        return result;
    }

    /** The columns each source has to deliver, in the source's order. */
    public Map<Scan, List<String>> neededFromSources() {
        Map<LogicalPlan, List<String>> live = liveColumns();
        Map<Scan, List<String>> result = new LinkedHashMap<>();
        for (LogicalPlan step : order) {
            if (step instanceof Scan s) result.put(s, live.get(step));
        }
        return result;
    }

    /** A readable account of every step, for EXPLAIN. */
    public String describe() {
        Map<LogicalPlan, List<String>> live = liveColumns();
        StringBuilder sb = new StringBuilder();
        int n = 1;
        for (LogicalPlan step : order) {
            StepFlow f = of(step);
            sb.append('[').append(n++).append("] ").append(f.command()).append("  ")
              .append(f.step()).append("   rows: ").append(f.rows()).append('\n');
            for (int i = 0; i < f.inputs().size(); i++) {
                String tag = f.inputs().size() > 1 ? "@" + i : "";
                InputFlow in = f.inputs().get(i);
                sb.append("     in").append(tag).append(":   ").append(join(in.in())).append('\n');
                sb.append("     used").append(tag).append(": ")
                  .append(in.used().isEmpty() ? "-" : join(in.used())).append('\n');
            }
            sb.append("     out:    ");
            for (int i = 0; i < f.out().size(); i++) {
                OutColumn c = f.out().get(i);
                if (i > 0) sb.append(' ');
                if (c.origin() == OutColumn.Origin.PRODUCED) sb.append('+');
                else if (c.origin() == OutColumn.Origin.UNKNOWN) sb.append('?');
                sb.append(c.name());
            }
            sb.append('\n');
            sb.append("     needed: ").append(join(live.get(step))).append('\n');
        }
        sb.append("     (+ produced by the step, ? not described; unmarked columns are carried)\n");
        return sb.toString();
    }

    private static String join(List<String> names) {
        return names.isEmpty() ? "-" : String.join(" ", names);
    }

    private static Set<String> names(List<String> list) {
        Set<String> s = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        s.addAll(list);
        return s;
    }
}
