package org.gorpipe.gornew.api.kernels;

import org.gorpipe.gornew.api.ColumnVector;

/**
 * Aggregates a contiguous run of one column, so a row model can answer over its own storage
 * instead of being asked cell by cell.
 *
 * The generic path reads a column through {@link ColumnVector}, which costs an interface call and a
 * null check per cell. A model knows better: the heap model's values are in a primitive array and
 * its nulls in a bitmap that can be counted a word at a time, and Arrow keeps a null count of its
 * own and its values in a buffer. Neither can express that through an accessor, which is why this
 * exists.
 *
 * Ranges are half-open, {@code [from, to)}. A model that has nothing better to offer simply does
 * not provide one and the caller uses {@link Kernels#generic()}.
 */
public interface AggregateKernel {

    /** How many values in the range are not null. */
    long countNonNull(ColumnVector column, int from, int to);

    /**
     * Count, sum and extremes of the non-null values, in one pass.
     *
     * One call rather than one per statistic on purpose: a query asking for a sum, an average, a
     * minimum and a maximum of the same column wants them all from a single walk. Splitting them
     * measured as twice the work on a column whose values still have to be parsed, which was worse
     * than the row-at-a-time path it replaced.
     *
     * @return the statistics, or null when the range holds no non-null value
     */
    Stats stats(ColumnVector column, int from, int to);

    /** What one walk of a range yields. An average is {@code total / count}. */
    record Stats(long count, double total, double min, double max) {}
}
