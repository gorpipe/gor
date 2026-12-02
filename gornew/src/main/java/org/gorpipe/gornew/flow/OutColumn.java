package org.gorpipe.gornew.flow;

import java.util.List;

/**
 * One column a step hands on, and where its values come from.
 *
 * Knowing which columns go out is not enough to optimize with. A column called Pos may be the
 * input's Pos passed along untouched, or a new value the step computed under the same name, and
 * only in the first case can the step move it without looking at it.
 *
 * @param sources for a carried column, the input column it is a copy of — more than one when a
 *                step combines inputs, as a merge does; empty otherwise
 */
public record OutColumn(String name, Origin origin, List<ColumnRef> sources) {

    public enum Origin {
        /** An input column's values, unchanged — the step routes them, at most. */
        CARRIED,
        /** Values the step produced: computed, aggregated, or read from a file. */
        PRODUCED,
        /** A step whose adapter cannot say; treated as producing everything. */
        UNKNOWN
    }

    public OutColumn {
        sources = List.copyOf(sources);
    }

    public static OutColumn carried(String name, ColumnRef... sources) {
        return new OutColumn(name, Origin.CARRIED, List.of(sources));
    }

    public static OutColumn produced(String name) {
        return new OutColumn(name, Origin.PRODUCED, List.of());
    }

    public static OutColumn unknown(String name) {
        return new OutColumn(name, Origin.UNKNOWN, List.of());
    }
}
