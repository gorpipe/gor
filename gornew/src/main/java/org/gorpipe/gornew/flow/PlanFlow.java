package org.gorpipe.gornew.flow;

import org.gorpipe.gornew.logical.LogicalPlan;
import org.gorpipe.gornew.logical.Scan;

import java.util.ArrayList;
import java.util.HashSet;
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
    private final Map<LogicalPlan, List<FlowColumn>> typed;
    private Map<LogicalPlan, Set<Integer>> liveIds;

    PlanFlow(LogicalPlan root, List<LogicalPlan> order, Map<LogicalPlan, StepFlow> flows,
             Map<LogicalPlan, List<FlowColumn>> typed) {
        this.root = root;
        this.order = List.copyOf(order);
        this.flows = flows;
        this.typed = typed;
    }

    /** A step's output header with types, in order. */
    public List<FlowColumn> typedOut(LogicalPlan step) {
        of(step);
        return typed.get(step);
    }

    /** The header arriving on one of a step's inputs, with types, in order. */
    public List<FlowColumn> typedIn(LogicalPlan step, int input) {
        return typedOut(step.children().get(input));
    }

    /** The columns of an input the step reads, with types, in the input's order. */
    public List<FlowColumn> typedUsed(LogicalPlan step, int input) {
        return pick(typedIn(step, input), of(step).inputs().get(input).used());
    }

    /**
     * The columns of a step's output that something after it needs, with types, in output order.
     *
     * What a step has to deliver: a source asked for only these reads only these.
     */
    public List<FlowColumn> typedNeeded(LogicalPlan step) {
        Set<Integer> needed = liveIds().get(step);
        List<FlowColumn> out = new ArrayList<>();
        for (FlowColumn f : typedOut(step)) if (needed != null && needed.contains(f.id())) out.add(f);
        return out;
    }

    /**
     * The columns of {@code header} that the given names pick out, in the header's order.
     *
     * A name picks the first column it matches, case-insensitively — the way Schema#indexOf
     * resolves a name, and so the column a step reading that name actually gets.
     */
    private static List<FlowColumn> pick(List<FlowColumn> header, List<String> names) {
        boolean[] chosen = new boolean[header.size()];
        for (String n : names) {
            for (int i = 0; i < header.size(); i++) {
                if (header.get(i).name().equalsIgnoreCase(n)) {
                    chosen[i] = true;
                    break;
                }
            }
        }
        List<FlowColumn> out = new ArrayList<>();
        for (int i = 0; i < chosen.length; i++) if (chosen[i]) out.add(header.get(i));
        return out;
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
        Map<LogicalPlan, Set<Integer>> live = liveIds();
        Map<LogicalPlan, List<String>> result = new IdentityHashMap<>();
        for (LogicalPlan step : order) {
            Set<Integer> needed = live.getOrDefault(step, Set.of());
            List<String> inOrder = new ArrayList<>();
            for (FlowColumn f : typedOut(step)) if (needed.contains(f.id())) inOrder.add(f.name());
            result.put(step, inOrder);
        }
        return result;
    }

    /** {@link #liveColumns}, by column id; worked out once. */
    private Map<LogicalPlan, Set<Integer>> liveIds() {
        if (liveIds != null) return liveIds;
        Map<LogicalPlan, Set<Integer>> live = backwards(root -> ids(typedOut(root)),
                (step, input) -> ids(typedUsed(step, input)));
        for (LogicalPlan step : order) {
            if (step instanceof Scan s && s.pushedFilter() != null) {
                // A filter the optimizer moved into the source is held as the source's own query
                // text, not as an expression, so which columns it reads is not known here. The
                // source keeps every column rather than risk dropping one the filter needs.
                live.put(step, ids(typedOut(step)));
            }
        }
        liveIds = live;
        return live;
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

    /**
     * For every source, the columns of it that some step reads as numbers without their type
     * being declared — the ones whose type has to be worked out before the query runs.
     *
     * Worked backwards like {@link #liveColumns}, but seeded only with what steps read at an
     * assumed type, and followed through the columns a step passes on, so a column renamed before
     * it is read still leads back to the source column it came from.
     */
    public Map<Scan, Set<String>> assumedFromSources() {
        Map<LogicalPlan, Set<Integer>> wanted = backwards(root -> new HashSet<>(),
                (step, input) -> {
                    Set<Integer> want = new HashSet<>();
                    for (FlowColumn f : pick(typedIn(step, input),
                            of(step).inputs().get(input).numeric())) {
                        if (!f.declared()) want.add(f.id());
                    }
                    return want;
                });
        Map<Scan, Set<String>> result = new LinkedHashMap<>();
        for (LogicalPlan step : order) {
            if (step instanceof Scan s) {
                Set<Integer> w = wanted.getOrDefault(step, Set.of());
                Set<String> named = names(List.of());
                for (FlowColumn f : typedOut(step)) if (w.contains(f.id())) named.add(f.name());
                if (!named.isEmpty()) result.put(s, named);
            }
        }
        return result;
    }

    /**
     * A pass from the result back to the sources, giving each step the ids of its output columns
     * that are wanted.
     *
     * The result is seeded by {@code atRoot}; each step then wants from each input what
     * {@code reads} says it reads there, plus the input columns behind every wanted output column
     * it passes on. A column passed on unchanged has the same id on both sides; one passed on from
     * several inputs — a MERGE — leads back to each. A wanted column whose name depends on other
     * input columns being there wants those too.
     */
    private Map<LogicalPlan, Set<Integer>> backwards(
            java.util.function.Function<LogicalPlan, Set<Integer>> atRoot,
            java.util.function.BiFunction<LogicalPlan, Integer, Set<Integer>> reads) {
        Map<LogicalPlan, Set<Integer>> wanted = new IdentityHashMap<>();
        wanted.put(root, new HashSet<>(atRoot.apply(root)));
        for (int i = order.size() - 1; i >= 0; i--) {
            LogicalPlan step = order.get(i);
            StepFlow flow = of(step);
            Set<Integer> needed = wanted.getOrDefault(step, Set.of());
            List<FlowColumn> outTypes = typedOut(step);
            List<LogicalPlan> children = step.children();
            for (int input = 0; input < children.size(); input++) {
                Set<Integer> want = new HashSet<>(reads.apply(step, input));
                List<FlowColumn> inTypes = typedIn(step, input);
                for (int j = 0; j < flow.out().size(); j++) {
                    OutColumn c = flow.out().get(j);
                    if (c.origin() != OutColumn.Origin.CARRIED || !needed.contains(outTypes.get(j).id())) {
                        continue;
                    }
                    for (ColumnRef r : c.sources()) {
                        if (r.input() == input) want.add(inTypes.get(r.index()).id());
                    }
                    for (ColumnRef r : c.namedBy()) {
                        if (r.input() == input) want.add(inTypes.get(r.index()).id());
                    }
                }
                wanted.computeIfAbsent(children.get(input), k -> new HashSet<>()).addAll(want);
            }
        }
        return wanted;
    }

    private static Set<Integer> ids(List<FlowColumn> cols) {
        Set<Integer> ids = new HashSet<>();
        for (FlowColumn f : cols) ids.add(f.id());
        return ids;
    }

    /** A readable account of every step, for EXPLAIN. */
    public String describe() {
        StringBuilder sb = new StringBuilder();
        int n = 1;
        for (LogicalPlan step : order) {
            StepFlow f = of(step);
            sb.append('[').append(n++).append("] ").append(f.command()).append("  ")
              .append(f.step()).append("   rows: ").append(f.rows()).append('\n');
            for (int i = 0; i < f.inputs().size(); i++) {
                String tag = f.inputs().size() > 1 ? "@" + i : "";
                InputFlow in = f.inputs().get(i);
                sb.append("     in").append(tag).append(":   ").append(typed(typedIn(step, i)))
                  .append('\n');
                List<FlowColumn> used = typedUsed(step, i);
                sb.append("     used").append(tag).append(": ")
                  .append(used.isEmpty() ? "-" : typed(used)).append('\n');
            }
            sb.append("     out:    ");
            List<FlowColumn> outTypes = typedOut(step);
            for (int i = 0; i < f.out().size(); i++) {
                OutColumn c = f.out().get(i);
                if (i > 0) sb.append(' ');
                if (c.origin() == OutColumn.Origin.PRODUCED) sb.append('+');
                else if (c.origin() == OutColumn.Origin.UNKNOWN) sb.append('?');
                sb.append(outTypes.get(i));
            }
            sb.append('\n');
            List<FlowColumn> needed = typedNeeded(step);
            sb.append("     needed: ").append(needed.isEmpty() ? "-" : typed(needed)).append('\n');
        }
        sb.append("     (+ produced by the step, ? not described; unmarked columns are carried;\n")
          .append("      a type in brackets is only assumed, not declared)\n");
        return sb.toString();
    }

    private static String typed(List<FlowColumn> cols) {
        StringBuilder sb = new StringBuilder();
        for (FlowColumn c : cols) {
            if (sb.length() > 0) sb.append(' ');
            sb.append(c);
        }
        return sb.toString();
    }

    private static Set<String> names(List<String> list) {
        Set<String> s = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        s.addAll(list);
        return s;
    }
}
