package org.gorpipe.gornew.flow;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * What one step of a query does with columns: which arrive on each input, which it reads, and
 * which it hands on and where each of those comes from.
 *
 * Computed from the plan, never stored on it — the optimizer and the macros reshape the plan, and
 * a flow kept alongside would go stale.
 *
 * @param command the command name as written in a query: "where", "group", "gor"
 * @param step    a short description of this particular step, for printing
 */
public record StepFlow(String command, String step, List<InputFlow> inputs, List<OutColumn> out,
                       RowEffect rows) {

    public StepFlow {
        inputs = List.copyOf(inputs);
        out = List.copyOf(out);
    }

    public List<String> outNames() {
        List<String> names = new ArrayList<>(out.size());
        for (OutColumn c : out) names.add(c.name());
        return names;
    }

    /**
     * The columns of {@code input} this step hands on without reading them.
     *
     * These are the ones a step can move without taking apart: carried, and not used. A WHERE on
     * Count passes everything but Count this way.
     */
    public List<String> untouched(int input) {
        Set<String> used = names(inputs.get(input).used());
        List<String> result = new ArrayList<>();
        for (OutColumn c : out) {
            if (c.origin() != OutColumn.Origin.CARRIED) continue;
            for (ColumnRef r : c.sources()) {
                if (r.input() == input && !used.contains(r.column())) result.add(r.column());
            }
        }
        return result;
    }

    /** The columns of {@code input} that do not reach the output. */
    public List<String> dropped(int input) {
        List<String> in = inputs.get(input).in();
        boolean[] kept = new boolean[in.size()];
        for (OutColumn c : out) {
            for (ColumnRef r : c.sources()) if (r.input() == input) kept[r.index()] = true;
        }
        List<String> result = new ArrayList<>();
        for (int i = 0; i < in.size(); i++) if (!kept[i]) result.add(in.get(i));
        return result;
    }

    /** Column names compare the way Schema#indexOf resolves them. */
    static Set<String> names(List<String> list) {
        Set<String> s = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        s.addAll(list);
        return s;
    }
}
