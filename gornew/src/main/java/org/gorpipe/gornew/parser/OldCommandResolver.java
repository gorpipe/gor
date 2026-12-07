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

    /**
     * The rows of a source old gorpipe reads, as {@code gor -s Src x.gord} or {@code nor -h x.tsv},
     * or null if old gorpipe cannot be asked for them here. A NOR source's rows are without old
     * gorpipe's ChromNOR and PosNOR.
     */
    default org.gorpipe.gornew.api.DataSource openSource(String source, boolean nor) {
        return null;
    }
}
