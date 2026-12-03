package org.gorpipe.gornew.flow;


import org.gorpipe.gornew.logical.LogicalPlan;
import org.gorpipe.gornew.logical.OldCommand;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Adapters for old gorpipe commands: what one does with columns, as far as is known.
 *
 * An old command is described by what old gorpipe said of it when the query was parsed
 * ({@code OldHeader}) — as only renaming columns, or as copying and reading the columns it was
 * said to — or by an adapter registered under its name, from a module that can see the old engine.
 * A command nothing describes gets {@link OpaqueAdapter}, which assumes the worst. gornew's own
 * steps are not adapted: each describes itself ({@code LogicalPlan#flow}).
 */
public final class CommandAdapters {

    /** Adapters for old gorpipe commands, registered by name. */
    private static final Map<String, CommandAdapter> ADAPTERS = new ConcurrentHashMap<>();

    private CommandAdapters() {}

    /** Registers, or replaces, the adapter for an old gorpipe command. Names are case-insensitive. */
    public static void register(String command, CommandAdapter adapter) {
        ADAPTERS.put(command.toLowerCase(), adapter);
    }

    /** The adapter for an old gorpipe command, or the pessimistic default when there is none. */
    public static CommandAdapter forCommand(String command) {
        return ADAPTERS.getOrDefault(command.toLowerCase(), OpaqueAdapter.INSTANCE);
    }

    /** The adapter for an old gorpipe command as it stands in a plan. */
    public static CommandAdapter forOldCommand(OldCommand o) {
        if (o.header() != null && o.header().headerOnly()) return HeaderOnlyAdapter.INSTANCE;
        if (o.header() != null && o.header().described()) return DescribedOldCommandAdapter.INSTANCE;
        return forCommand(o.commandName());
    }

    /**
     * The adapter that fits every command: it reads every column, and nothing is known of where
     * its output columns come from.
     */
    public static CommandAdapter generic() {
        return OpaqueAdapter.INSTANCE;
    }

    /** The name a query gives a step an adapter describes: an old command's own. */
    static String nameOf(LogicalPlan step) {
        return step instanceof OldCommand o ? o.commandName().toLowerCase()
                : step.getClass().getSimpleName().toLowerCase();
    }

    /** Whether an old gorpipe command has an adapter of its own. */
    public static boolean described(String command) {
        return ADAPTERS.containsKey(command.toLowerCase());
    }
}
