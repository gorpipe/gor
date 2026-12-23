package org.gorpipe.gornew.flow;

/**
 * What a step does to rows, as opposed to columns.
 *
 * Whether an unused column can be moved without being looked at depends on this as much as on the
 * column itself: a filter keeps the rows that survive whole, a sort keeps every row whole in a new
 * order, while an aggregate makes new rows that no input column survives into.
 */
public enum RowEffect {
    /** Every row produces one row, in order: SELECT, CALC. */
    PRESERVED,
    /** Some rows are kept, in order: WHERE, TOP. */
    FILTERED,
    /** Every row is kept, in another order: SORT. */
    REORDERED,
    /** Rows of several inputs are interleaved: MERGE. */
    COMBINED,
    /** Rows of two inputs are paired: JOIN. */
    PAIRED,
    /** Rows are collapsed into new ones: GROUP. */
    AGGREGATED,
    /** Rows come from a file: a source. */
    READ,
    /** Not known. */
    UNKNOWN
}
