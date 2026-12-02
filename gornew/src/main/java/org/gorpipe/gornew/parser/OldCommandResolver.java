package org.gorpipe.gornew.parser;

import org.gorpipe.gornew.logical.OldHeader;

import java.util.List;

/**
 * Asks old gorpipe what header a command it runs will give.
 *
 * gornew cannot see old gorpipe; a module that can supplies this, so that a step after an old
 * command can name the columns the command renamed or added, and the column flow can follow
 * columns through it.
 */
@FunctionalInterface
public interface OldCommandResolver {

    /**
     * The header {@code command} gives for {@code inputHeader}, or null if that is not known.
     *
     * {@code genomic} is false for NOR input, whose first two columns are not a position.
     *
     * @throws IllegalArgumentException or any parsing error of old gorpipe's, when the command
     *                                  is not valid for that header
     */
    OldHeader resolve(String command, List<String> inputHeader, boolean genomic, String args);
}
