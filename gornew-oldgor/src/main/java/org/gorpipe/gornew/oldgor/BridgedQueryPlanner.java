package org.gorpipe.gornew.oldgor;

import gorsat.Commands.Analysis;
import gorsat.Commands.CommandInfo;
import gorsat.Commands.CommandParsingResult;
import org.gorpipe.gor.session.GorContext;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.flow.ColumnFlowAnalyzer;
import org.gorpipe.gornew.flow.FlowColumn;
import org.gorpipe.gornew.logical.LogicalPlan;
import org.gorpipe.gornew.logical.OldCommand;
import org.gorpipe.gornew.logical.OldHeader;
import org.gorpipe.gornew.physical.PhysicalPlan;
import org.gorpipe.gornew.physical.ProjectionExec;
import org.gorpipe.gornew.planner.QueryPlanner;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * A query planner that handles all logical nodes supported by {@link QueryPlanner}, and
 * additionally maps {@link OldCommand} nodes to the old gorpipe Analysis engine via
 * {@link OldAnalysisAdapter}.
 *
 * Any pipe command that is not natively re-implemented in gornew falls through the parser as an
 * {@code OldCommand} node. {@code BridgedQueryPlanner} looks up that command in the old gorpipe
 * registry (via {@link CommandRegistryAdapter}) and wraps it in an {@code OldAnalysisAdapter}, so
 * the old execution model is transparently bridged into the new physical plan.
 *
 * Commands that are purely header-transforming (e.g. RENAME, which returns a null Analysis step)
 * are handled by passing rows through unchanged while updating the output schema to reflect the
 * new column names.
 */
public class BridgedQueryPlanner extends QueryPlanner {

    private final Supplier<GorContext> contextOf;
    private final boolean fuse;
    private volatile GorContext gorContext;

    /**
     * @param contextOf gives the GOR session context passed to old-engine commands during argument
     *                  validation and execution; asked for only when a query has an old command
     * @param fuse      whether adjacent old steps run as one old pipeline
     */
    public BridgedQueryPlanner(Supplier<GorContext> contextOf, boolean fuse) {
        this.contextOf = contextOf;
        this.fuse = fuse;
    }

    public BridgedQueryPlanner(Supplier<GorContext> contextOf) {
        this(contextOf, org.gorpipe.gornew.api.ExecutionContext.FUSE_OLD_DEFAULT);
    }

    public BridgedQueryPlanner(GorContext gorContext) {
        this(() -> gorContext);
    }

    /** The GOR session context, asked for the first time it is needed. */
    protected GorContext gorContext() {
        GorContext c = gorContext;
        if (c == null) {
            synchronized (this) {
                c = gorContext;
                if (c == null) gorContext = c = contextOf.get();
            }
        }
        return c;
    }

    @Override
    public PhysicalPlan plan(LogicalPlan logical) {
        PhysicalPlan pre = preplanned(logical);
        if (pre != null) return pre;
        if (logical instanceof OldCommand oc) return planOldCommand(oc);
        return super.plan(logical);
    }

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(BridgedQueryPlanner.class);

    private PhysicalPlan planOldCommand(OldCommand oc) {
        PhysicalPlan p = planOldStep(oc);
        String[] args = CommandRegistryAdapter.splitArgs(oc.args());
        if (oc.commandName().equalsIgnoreCase("write") && DiscardPartialWriteExec.writesOneFile(args)) {
            return new DiscardPartialWriteExec(p, args[0]);
        }
        return p;
    }

    private PhysicalPlan planOldStep(OldCommand oc) {
        if (fuse) {
            List<Step> run = run(oc);
            if (run.size() > 1) return planRun(run);
        }
        // The command and why only: its arguments may name files, and a file name may identify
        // a person.
        LOG.debug("Running {} on old gorpipe: {}", oc.commandName().toUpperCase(java.util.Locale.ROOT), oc.why());
        PhysicalPlan child = plan(oc.input());
        Schema inSchema = oc.input().schema();
        String argsStr = oc.args();
        String[] argsArr = CommandRegistryAdapter.splitArgs(argsStr);

        // The header old gorpipe gives: as the parser asked for it, or asked for now. Its schema
        // takes the types from the input, so a column a header-only command renamed keeps its type.
        OldHeader oldHeader = oc.header() != null ? oc.header()
                : OldCommandHeaderResolver.resolve(gorContext(), oc.commandName(), inSchema, argsStr);
        Schema outSchema = oldHeader.schema(inSchema);

        // A command that only renames columns hands the input's batches on under the new names;
        // old gorpipe has nothing to do with the rows.
        if (oldHeader.headerOnly()) return QueryPlanner.renamed(child, outSchema);

        // The command is set up for the header it was described with when the query was parsed.
        // The optimizer may since have dropped input columns nothing needs — only ever ones the
        // command's adapter said it does not read — so each row is laid out to that header, with
        // an empty cell where a column was dropped.
        // NOR rows reach old gorpipe behind two placeholder columns, as old gorpipe runs them.
        List<String> described = oldHeader.in();
        boolean nor = !inSchema.genomicOrdered();
        List<String> given = nor ? OldCommandHeaderResolver.withNorPrefix(described) : described;
        String oldHeaderText = String.join("\t", given);
        int[] layout = OldAnalysisAdapter.layout(described, inSchema);

        // Build the analysis factory. We re-invoke init() at execution time so that each
        // execution gets a fresh Analysis instance with its own state.
        CommandInfo info = CommandRegistryAdapter.lookup(oc.commandName());
        Supplier<Analysis> factory = () -> {
            CommandParsingResult r = info.init(gorContext(), nor, oldHeaderText, argsStr, argsArr, null);
            return r != null && r.step() != null ? r.step() : new Analysis() { };
        };

        // Columns picked and reordered, each row passed on: nothing for old gorpipe to do. NOR rows
        // too — a pick of columns needs none of the placeholder columns old gorpipe would add.
        if (oldHeader.described() && !oldHeader.from().contains(null)
                && oldHeader.rows() == OldHeader.Rows.PRESERVED) {
            PhysicalPlan p = projection(child, oldHeader, layout, outSchema);
            if (p != null) return p;
        }

        // A command known to pass each row on, keeping or dropping it, is shown only what it reads
        // and only gives back what it makes; the rest comes from the input as it is.
        if (traceable(oldHeader, nor)) {
            return new TracedOldCommandExec(child, factory, outSchema, oldHeader, layout,
                    oc.commandName() + " " + argsStr, inferred(oc, factory, layout, nor));
        }

        return new OldAnalysisAdapter(child, factory, outSchema, described, layout,
                OldAnalysisAdapter.QUERY_BATCH_SIZE, nor, inferred(oc, factory, layout, nor));
    }

    /** An old step as the planner sees it: its header, and its input and output as gornew has them. */
    private record Step(OldCommand oc, OldHeader header, Schema in, Schema out, boolean nor, int[] layout) {
        boolean fusable() {
            return !header.headerOnly() && !oc.commandName().equalsIgnoreCase("write");
        }
    }

    private Step step(OldCommand oc) {
        Schema in = oc.input().schema();
        OldHeader h = oc.header() != null ? oc.header()
                : OldCommandHeaderResolver.resolve(gorContext(), oc.commandName(), in, oc.args());
        return new Step(oc, h, in, h.schema(in), !in.genomicOrdered(), OldAnalysisAdapter.layout(h.in(), in));
    }

    /**
     * The run of old steps that ends with {@code top}, first step first: each step's input the
     * step before it, as that step gives it — every column, in its place — so that old gorpipe can
     * hand rows from one to the next as they are. A step that only renames columns, or writes,
     * ends a run, as does anything that is not an old step.
     */
    private List<Step> run(OldCommand top) {
        List<Step> run = new ArrayList<>();
        Step upper = step(top);
        if (!upper.fusable()) return List.of(upper);
        run.add(upper);
        while (upper.oc().input() instanceof OldCommand below && preplanned(below) == null) {
            Step lower = step(below);
            if (!lower.fusable() || lower.nor() != upper.nor() || !takesAsGiven(upper, lower)) break;
            run.add(lower);
            upper = lower;
        }
        java.util.Collections.reverse(run);
        return run;
    }

    /** Whether {@code upper} was described for exactly what {@code lower} gives, every column in place. */
    private static boolean takesAsGiven(Step upper, Step lower) {
        if (upper.layout().length != upper.in().size() || !OldAnalysisAdapter.isIdentity(upper.layout())) return false;
        if (lower.out().size() != upper.in().size()) return false;
        for (int i = 0; i < lower.out().size(); i++) {
            if (!lower.out().field(i).name().equals(upper.in().field(i).name())) return false;
        }
        return true;
    }

    /**
     * Adjacent old steps run as one old pipeline: rows go from one step to the next as old
     * gorpipe's own, and only the first step's input and the last step's output are batches.
     * Between steps the types a step needs are inferred as old gorpipe infers them. A run whose
     * every step is traceable, all keeping every row or all keeping or dropping, is traced as one
     * command: shown the input cells any step reads, its claim checked at its ends.
     */
    private PhysicalPlan planRun(List<Step> run) {
        Step first = run.get(0);
        Step last = run.get(run.size() - 1);
        List<String> labels = new ArrayList<>(run.size());
        List<Supplier<Analysis>> steps = new ArrayList<>(run.size());
        for (Step s : run) {
            LOG.debug("Running {} on old gorpipe, with the old steps next to it: {}",
                    s.oc().commandName().toUpperCase(java.util.Locale.ROOT), s.oc().why());
            labels.add(s.oc().commandName() + " " + s.oc().args());
            steps.add(analysis(s));
        }
        Supplier<Analysis> factory = () -> {
            Analysis head = steps.get(0).get();
            Analysis rest = steps.get(1).get();
            for (int i = 2; i < steps.size(); i++) rest = rest.$bar(steps.get(i).get());
            // Types for the steps after the first are inferred as old gorpipe infers them in its own
            // pipelines, which start untyped: the first step has typed input only if it needs
            // types, and passes them on only if it also keeps them.
            boolean typed = head.isTypeInformationNeeded() && head.isTypeInformationMaintained();
            rest = gorsat.process.PipeInstance.injectTypeInferral(rest, typed,
                    typed ? head.columnsWithoutTypes(null) : null);
            return head.$bar(rest);
        };
        PhysicalPlan child = plan(first.oc().input());
        int[] infer = inferred(first.oc(), steps.get(0), first.layout(), first.nor());
        String label = String.join(" | ", labels);
        OldHeader traced = traced(run);
        if (traced != null) {
            return new TracedOldCommandExec(child, factory, last.out(), traced, first.layout(), label, infer);
        }
        return new OldAnalysisAdapter(child, factory, last.out(), first.header().in(), first.layout(),
                OldAnalysisAdapter.QUERY_BATCH_SIZE, first.nor(), infer);
    }

    /** A fresh instance of the step's old command, set up for the header it was described with. */
    private Supplier<Analysis> analysis(Step s) {
        String args = s.oc().args();
        String[] argsArr = CommandRegistryAdapter.splitArgs(args);
        List<String> given = s.nor() ? OldCommandHeaderResolver.withNorPrefix(s.header().in()) : s.header().in();
        String header = String.join("\t", given);
        CommandInfo info = CommandRegistryAdapter.lookup(s.oc().commandName());
        boolean nor = s.nor();
        return () -> {
            CommandParsingResult r = info.init(gorContext(), nor, header, args, argsArr, null);
            return r != null && r.step() != null ? r.step() : new Analysis() { };
        };
    }

    /** The run's header as one traceable command's, or null when it cannot be traced as one. */
    private static OldHeader traced(List<Step> run) {
        List<OldHeader> headers = new ArrayList<>(run.size());
        for (Step s : run) {
            if (!traceable(s.header(), s.nor())) return null;
            headers.add(s.header());
        }
        return compose(headers);
    }

    /**
     * The header of steps run one after the other, first step first, as one command's: what it is
     * given is the first step's input; what it gives, the last step's output; an output column is
     * a copy of the input column it was copied from through every step, or made; what it reads,
     * every input column a step reads that reaches that step unchanged. Null when the steps do not
     * agree on what they do with rows, when a header names a column twice, or when a step does not
     * take exactly what the one before it gives.
     */
    static OldHeader compose(List<OldHeader> steps) {
        OldHeader.Rows rows = steps.get(0).rows();
        if (rows != OldHeader.Rows.PRESERVED && rows != OldHeader.Rows.FILTERED) return null;
        List<String> in = steps.get(0).in();
        if (hasDuplicates(in)) return null;
        // For each column of the current step's input, the first step's input column it is, or -1.
        int[] source = new int[in.size()];
        for (int k = 0; k < source.length; k++) source[k] = k;
        java.util.TreeSet<Integer> read = new java.util.TreeSet<>();
        boolean readsAll = false;
        List<String> current = in;
        for (OldHeader h : steps) {
            if (h.rows() != rows || !h.described() || h.headerOnly()
                    || !h.in().equals(current) || hasDuplicates(h.out())) {
                return null;
            }
            if (h.reads() == null) {
                readsAll = true;
            } else {
                for (String r : h.reads()) {
                    int k = current.indexOf(r);
                    if (k < 0) return null;
                    if (source[k] >= 0) read.add(source[k]);
                }
            }
            int[] next = new int[h.out().size()];
            for (int j = 0; j < next.length; j++) {
                String f = h.from().get(j);
                if (f == null) {
                    next[j] = -1;
                } else {
                    int k = current.indexOf(f);
                    if (k < 0) return null;
                    next[j] = source[k];
                }
            }
            source = next;
            current = h.out();
        }
        List<String> from = new ArrayList<>(source.length);
        java.util.Set<Integer> copied = new java.util.HashSet<>();
        for (int s : source) {
            // An input column copied to two outputs is matched by name to one of them only.
            if (s >= 0 && !copied.add(s)) return null;
            from.add(s < 0 ? null : in.get(s));
        }
        List<String> reads = null;
        if (!readsAll) {
            reads = new ArrayList<>(read.size());
            for (int k : read) reads.add(in.get(k));
        }
        return new OldHeader(in, current, false, from, reads, rows);
    }

    private static boolean hasDuplicates(List<String> names) {
        return new java.util.HashSet<>(names).size() != names.size();
    }

    /**
     * The columns, as positions in the described header, whose types the command is to be given as
     * old gorpipe would infer them: for a command that needs types, those of the columns it gets
     * whose type gornew only assumes. Old gorpipe's Chrom and Pos are always typed.
     */
    private static int[] inferred(OldCommand oc, Supplier<Analysis> factory, int[] layout, boolean nor) {
        List<FlowColumn> typed = ColumnFlowAnalyzer.analyze(oc).typedIn(oc, 0);
        int[] assumed = new int[layout.length];
        int n = 0;
        for (int k = 0; k < layout.length; k++) {
            if ((nor || k > 1) && layout[k] >= 0 && !typed.get(layout[k]).declared()) assumed[n++] = k;
        }
        // Setting the command up can mean reading files (MAP, INSET), so it is asked only if need be.
        if (n == 0) return new int[0];
        Analysis probe = factory.get();
        boolean needed;
        try {
            needed = probe.isTypeInformationNeeded();
        } finally {
            CommandRegistryAdapter.discard(probe);
        }
        if (!needed) return new int[0];
        return java.util.Arrays.copyOf(assumed, n);
    }

    /**
     * Whether the command's output rows can be traced to its input rows, so it can be run on the
     * cells it reads alone. Not for NOR rows, whose two placeholder columns old gorpipe adds.
     */
    private static boolean traceable(OldHeader h, boolean nor) {
        return !nor && h.described() && (h.rows() == OldHeader.Rows.PRESERVED
                || (h.rows() == OldHeader.Rows.FILTERED && !h.from().contains(null)));
    }

    /** The output as input columns picked by name, if every one is still in the input; else null. */
    private static PhysicalPlan projection(PhysicalPlan child, OldHeader h, int[] layout, Schema outSchema) {
        List<String> described = h.in();
        boolean[] taken = new boolean[described.size()];
        int[] indexes = new int[h.out().size()];
        for (int j = 0; j < indexes.length; j++) {
            String source = h.from().get(j);
            int k = 0;
            while (k < described.size() && (taken[k] || !Objects.equals(described.get(k), source))) k++;
            if (k == described.size() || layout[k] < 0) return null;
            taken[k] = true;
            indexes[j] = layout[k];
        }
        return new ProjectionExec(child, indexes, outSchema);
    }
}
