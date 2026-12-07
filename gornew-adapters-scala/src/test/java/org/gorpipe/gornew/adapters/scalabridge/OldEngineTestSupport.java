package org.gorpipe.gornew.adapters.scalabridge;


/**
 * Shared helper for tests that need the old gorpipe command / source registries populated.
 *
 * The old engine uses static `register()` methods on {@code GorPipeCommands} and
 * {@code GorInputSources} to populate its lookup tables. Until those are called, old commands are
 * not findable by name.
 *
 * Most gornew tests do not need this because they either:
 *  - Use only gornew-native commands (top, where, select, calc, group, merge, sort, write, pgor), or
 *  - Supply custom `Analysis` subclasses directly (as in {@link OldAnalysisAdapterTest}).
 *
 * Tests that go through {@link CommandRegistryAdapter} (looking up old commands by name) should
 * call {@link #ensureOldEngineReady()} once in `@BeforeClass`.
 */
public final class OldEngineTestSupport {

    private static volatile boolean initialised = false;

    private OldEngineTestSupport() {}

    public static synchronized void ensureOldEngineReady() {
        if (!initialised) {
            // As gornew sets old gorpipe up, so a step the tests skip shows in them too.
            CommandRegistryAdapter.ensureRegistered();
            initialised = true;
        }
    }
}
