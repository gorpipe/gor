package org.gorpipe.gornew.oldgor;

import gorsat.Commands.Analysis;
import gorsat.Commands.CommandInfo;
import gorsat.Commands.CommandParseUtilities;
import gorsat.Commands.CommandParsingResult;
import gorsat.process.GenericSessionFactory;
import gorsat.process.GorPipeCommands;
import gorsat.process.PipeInstance;
import org.gorpipe.gor.session.GorContext;
import org.gorpipe.gor.session.GorSession;

import java.util.Arrays;
import java.util.function.Supplier;

/**
 * Looks up old gorpipe pipe commands by name and builds ready-to-wrap {@code Analysis} instances
 * for {@code OldAnalysisAdapter}. This unlocks the ~107 old commands that gornew doesn't (yet)
 * re-implement natively.
 *
 * Usage:
 * <pre>
 *   GorContext ctx = CommandRegistryAdapter.defaultContext();
 *   Supplier&lt;Analysis&gt; factory = CommandRegistryAdapter.factory("WHERE", new String[]{"Chrom = 'chr1'"}, inputHeader, ctx);
 *   PhysicalPlan plan = new OldAnalysisAdapter(input, factory, schema);
 * </pre>
 *
 * Notes:
 * <ul>
 *   <li>{@code ensureRegistered()} is idempotent and lazy. Tests that need the full catalogue can
 *   call it once in {@code @BeforeClass} instead of building a context here.</li>
 *   <li>The supplied {@code header} must be tab-separated and start with the column names — old
 *   commands inspect it during argument validation.</li>
 *   <li>For commands that need session-level state (cache, drivers, auth) the supplied
 *   {@code GorContext} should be a real one, e.g. from {@code defaultContext()}.</li>
 * </ul>
 */
public final class CommandRegistryAdapter {

    private static boolean registered = false;

    private CommandRegistryAdapter() {
    }

    public static synchronized void ensureRegistered() {
        if (!registered) {
            // PipeInstance also points DynIterator at the query builder, which MAP, MULTIMAP, INSET
            // and every other command reading a file or a nested query open it with; without it
            // they failed with a NullPointerException outside the tests, which set it up themselves.
            PipeInstance.initialize();
            registered = true;
        }
    }

    /**
     * A command's arguments as old gorpipe hands them to it: split on spaces outside quotes, so a
     * quoted message or string with spaces in it stays one argument.
     */
    public static String[] splitArgs(String args) {
        if (args == null || args.trim().isEmpty()) return new String[0];
        return Arrays.stream(CommandParseUtilities.quoteSafeSplit(args.trim(), ' '))
                .filter(s -> !s.isEmpty()).toArray(String[]::new);
    }

    /** Looks up an old-engine pipe command by name (case-insensitive). Throws if absent. */
    public static CommandInfo lookup(String name) {
        ensureRegistered();
        CommandInfo info = GorPipeCommands.getInfo(name);
        if (info == null) throw new IllegalArgumentException("Unknown gorpipe command: " + name);
        return info;
    }

    /** Builds an {@code Analysis} for the named command with the supplied args and input header. */
    public static Analysis buildAnalysis(String name, String[] args, String header, GorContext ctx) {
        CommandInfo info = lookup(name);
        String argString = String.join(" ", args);
        CommandParsingResult result = info.init(ctx, false, header, argString, args, null);
        if (result == null || result.step() == null) {
            throw new IllegalStateException("Command " + name + " returned no Analysis");
        }
        return result.step();
    }

    /**
     * Closes what a step set up only to be asked about — its header, whether it needs types — has
     * opened. Setting a command up can open files: a MERGE or JOIN opens its right-hand source.
     * The step is finished in error state, as old gorpipe finishes the steps of a pipeline that
     * failed to build, so it reads nothing more and writes nothing.
     */
    public static void discard(Analysis step) {
        if (step == null) return;
        try {
            step.securedFinish(new IllegalStateException("Set up to be asked about, never run"));
        } catch (RuntimeException e) {
            // securedFinish rethrows the cause it was given; a step that failed to close is no
            // reason to fail the query it was only asked about.
        }
    }

    /** Convenience: returns a thunk suitable for the OldAnalysisAdapter constructor. */
    public static Supplier<Analysis> factory(String name, String[] args, String header, GorContext ctx) {
        return () -> buildAnalysis(name, args, header, ctx);
    }

    /**
     * Builds a default GorSession + GorContext rooted at the current working directory, suitable
     * for stateless or session-tolerant commands. Callers that need project-rooted lookups should
     * build their own session via {@code GenericSessionFactory(root, cacheDir)}.
     */
    public static GorContext defaultContext() {
        return defaultContext("", "/tmp/gornew-cache");
    }

    /** As {@link #defaultContext()}, rooted at {@code root} with its cache in {@code cacheDir}. */
    public static GorContext defaultContext(String root, String cacheDir) {
        return newSession(root, cacheDir, "").getGorContext();
    }

    /**
     * A new old-engine session rooted at {@code root}, whose file reader hands
     * {@code securityContext} to the storage drivers. Whoever asks for it closes it (see
     * {@code BridgedOldEngine}).
     */
    public static GorSession newSession(String root, String cacheDir, String securityContext) {
        ensureRegistered();
        GenericSessionFactory factory = new GenericSessionFactory(root, cacheDir);
        factory.setSecurityContext(securityContext);
        return factory.create();
    }
}
