package org.gorpipe.compat;

import java.nio.file.Path;

/**
 * The GOR implementation the corpus runs against.
 *
 * By default the engine in this repository, in-process. With
 * -Dcompat.engine=command the corpus runs another implementation as an external
 * program instead (a new engine, or this one's own command line), described by
 * a command template; see {@link CommandEngine}.
 */
public interface Engine {

    String PROPERTY = "compat.engine";

    /** Runs the query in the project root, with an optional engine config file. */
    CompatResult run(String query, Path projectRoot, Path configFile);

    /** The engine the system properties select. */
    static Engine current() {
        String kind = System.getProperty(PROPERTY, "inprocess").trim();
        switch (kind) {
            case "inprocess":
                return CompatExecutor::run;
            case "command":
                return CommandEngine.fromSystemProperties();
            default:
                throw new IllegalArgumentException("Unknown " + PROPERTY + " '" + kind
                        + "': expected inprocess or command");
        }
    }
}
