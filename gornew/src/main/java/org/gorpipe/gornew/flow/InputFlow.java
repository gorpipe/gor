package org.gorpipe.gornew.flow;

import java.util.List;

/**
 * One input of a step: the columns that arrive, and the ones the step reads values from.
 *
 * "Used" means read — compared, computed with, grouped on. A column the step only routes is not
 * used: SELECT and TOP read no values at all, and a WHERE on Count uses Count and nothing else,
 * however many columns it passes on.
 *
 * "Numeric" are the used columns the step reads as numbers, so whose type decides the answer: a
 * WHERE on Count compares it as a number, but a GROUP key or a SORT tie-break reads text, and a
 * GROUP -ic names the type itself. Unless a step says otherwise every used column is taken to be
 * read as a number, which is the safe assumption: at worst a type is worked out that was not
 * needed.
 *
 * All lists keep the input's own order and spelling.
 */
public record InputFlow(List<String> in, List<String> used, List<String> numeric) {

    public InputFlow {
        in = List.copyOf(in);
        used = List.copyOf(used);
        numeric = List.copyOf(numeric);
    }

    public InputFlow(List<String> in, List<String> used) {
        this(in, used, used);
    }
}
