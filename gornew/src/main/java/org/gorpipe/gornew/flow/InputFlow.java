package org.gorpipe.gornew.flow;

import java.util.List;

/**
 * One input of a step: the columns that arrive, and the ones the step reads values from.
 *
 * "Used" means read — compared, computed with, grouped on. A column the step only routes is not
 * used: SELECT and TOP read no values at all, and a WHERE on Count uses Count and nothing else,
 * however many columns it passes on.
 *
 * Both lists keep the input's own order and spelling.
 */
public record InputFlow(List<String> in, List<String> used) {

    public InputFlow {
        in = List.copyOf(in);
        used = List.copyOf(used);
    }
}
