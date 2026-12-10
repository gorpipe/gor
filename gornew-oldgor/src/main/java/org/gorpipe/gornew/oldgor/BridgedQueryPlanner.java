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
    private volatile GorContext gorContext;

    /**
     * @param contextOf gives the GOR session context passed to old-engine commands during argument
     *                  validation and execution; asked for only when a query has an old command
     */
    public BridgedQueryPlanner(Supplier<GorContext> contextOf) {
        this.contextOf = contextOf;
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
        if (n == 0 || !factory.get().isTypeInformationNeeded()) return new int[0];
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
