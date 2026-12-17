package org.gorpipe.gornew.api.kernels;

import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.NullBitmap;

/**
 * Applies a comparison to a whole column, so a model can filter over its own storage.
 *
 * WHERE is the most common thing a query does, and evaluating it a cell at a time through
 * {@link ColumnVector} costs an interface call and a null check per row to read values the model
 * already has in an array or a buffer. Worse, since a numeric column keeps the text it was read as
 * until a number is wanted, the generic route reaches for {@code getDouble}, which for text has to
 * build a String per row — the largest per-row allocation left in the engine.
 *
 * Each method fills {@code out} for rows {@code [from, to)} and marks rows whose value is null,
 * whose comparison is null rather than false. A kernel that cannot handle the columns it is given
 * returns false and the caller evaluates the predicate itself.
 */
public interface FilterKernel {

    /** Compares a numeric column against a constant. */
    boolean compareToConstant(ColumnVector column, CompareOp op, double constant,
                              int from, int to, boolean[] out, NullBitmap nulls);

    /** Compares two numeric columns row for row. */
    boolean compareColumns(ColumnVector left, CompareOp op, ColumnVector right,
                           int from, int to, boolean[] out, NullBitmap nulls);

    /** Compares a text column against a constant, ordered as {@link String#compareTo} does. */
    boolean compareToText(ColumnVector column, CompareOp op, String constant,
                          int from, int to, boolean[] out, NullBitmap nulls);
}
