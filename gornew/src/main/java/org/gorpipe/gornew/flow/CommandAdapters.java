package org.gorpipe.gornew.flow;

import org.gorpipe.gornew.api.DataSource;

import org.gorpipe.gornew.adapters.PartitionedGenomicDataSource;
import org.gorpipe.gornew.logical.AtExtrema;
import org.gorpipe.gornew.logical.Calc;
import org.gorpipe.gornew.logical.GroupWindow;
import org.gorpipe.gornew.logical.Join;
import org.gorpipe.gornew.logical.LeftJoin;
import org.gorpipe.gornew.logical.Limit;
import org.gorpipe.gornew.logical.LogicalPlan;
import org.gorpipe.gornew.logical.Merge;
import org.gorpipe.gornew.logical.OldCommand;
import org.gorpipe.gornew.logical.Projection;
import org.gorpipe.gornew.logical.Scan;
import org.gorpipe.gornew.logical.Selection;
import org.gorpipe.gornew.logical.Sort;
import org.gorpipe.gornew.logical.VarJoin;
import org.gorpipe.gornew.logical.Write;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The adapters, by the command name a query uses.
 *
 * Keyed by command rather than by plan node so that a command gornew does not implement itself —
 * one that reaches the plan as an {@link OldCommand} and runs on old gorpipe — can be described
 * by registering an adapter under its name, from a module that can see the old engine. A command
 * with no adapter is described by {@link OpaqueAdapter}, which assumes the worst.
 *
 * Only the commands the benchmark exercises have adapters so far.
 */
public final class CommandAdapters {

    private static final Map<String, CommandAdapter> ADAPTERS = new ConcurrentHashMap<>();

    static {
        CommandAdapter source = new SourceAdapter();
        register("gor", source);
        register("pgor", source);
        CommandAdapter rowFilter = new RowFilterAdapter();
        register("where", rowFilter);
        register("top", rowFilter);
        register("select", new ProjectionAdapter());
        register("calc", new CalcAdapter());
        register("sort", new SortAdapter());
        register("group", new GroupAdapter());
        register("merge", new MergeAdapter());
        register("join", new JoinAdapter());
    }

    private CommandAdapters() {}

    /** Registers, or replaces, the adapter for a command. Names are case-insensitive. */
    public static void register(String command, CommandAdapter adapter) {
        ADAPTERS.put(command.toLowerCase(), adapter);
    }

    /** The adapter for a command, or the pessimistic default when there is none. */
    public static CommandAdapter forCommand(String command) {
        return ADAPTERS.getOrDefault(command.toLowerCase(), OpaqueAdapter.INSTANCE);
    }

    /**
     * The adapter for a step of a plan.
     *
     * An old gorpipe command is taken as old gorpipe described it when the query was parsed: as
     * only renaming columns, or as copying and reading the columns it was said to. Otherwise the
     * command's own adapter, if it has one, and the generic one if not.
     */
    public static CommandAdapter forNode(LogicalPlan node) {
        // What old gorpipe said about an old command when the query was parsed, if anything.
        if (node instanceof OldCommand o && o.header() != null) {
            if (o.header().headerOnly()) return HeaderOnlyAdapter.INSTANCE;
            if (o.header().described()) return DescribedOldCommandAdapter.INSTANCE;
        }
        return forCommand(commandOf(node));
    }

    /**
     * The adapter that fits every command: it reads every column, and nothing is known of where
     * its output columns come from. A more specific adapter falls back on it for a form of its
     * command it cannot describe.
     */
    public static CommandAdapter generic() {
        return OpaqueAdapter.INSTANCE;
    }

    /** Whether a command has an adapter of its own. */
    public static boolean described(String command) {
        return ADAPTERS.containsKey(command.toLowerCase());
    }

    /** The command a plan node was parsed from, by the name a query would use. */
    public static String commandOf(LogicalPlan node) {
        if (node instanceof Scan s) {
            DataSource src = s.source();
            if (src instanceof org.gorpipe.gornew.sources.InferredTypesDataSource typed) src = typed.inner();
            return src instanceof PartitionedGenomicDataSource ? "pgor" : "gor";
        }
        if (node instanceof Selection) return "where";
        if (node instanceof Limit) return "top";
        if (node instanceof Projection) return "select";
        if (node instanceof Calc) return "calc";
        if (node instanceof Sort) return "sort";
        if (node instanceof GroupWindow) return "group";
        if (node instanceof Merge) return "merge";
        if (node instanceof Join) return "join";
        if (node instanceof LeftJoin) return "leftjoin";
        if (node instanceof VarJoin) return "varjoin";
        if (node instanceof AtExtrema a) return a.isMax() ? "atmax" : "atmin";
        if (node instanceof Write) return "write";
        if (node instanceof OldCommand o) return o.commandName().toLowerCase();
        return node.getClass().getSimpleName().toLowerCase();
    }
}
