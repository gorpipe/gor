package org.gorpipe.gornew.api;

/**
 * A column's values as one dense primitive array, for loops that test a whole batch at once.
 *
 * Read the way the old engine reads them: an empty cell is 0 as a whole number and NaN as a
 * double, so a comparison over the array needs no check for empty cells — which is what lets the
 * loop be a plain loop over an array, and the JIT turn it into vector instructions.
 *
 * A column that is still the text it was read as parses itself once into the array and keeps it,
 * so a later step reading the same column as a number reads the array, not the text again. Either
 * method answers null when the column cannot give an array — a cell that does not parse as the
 * number asked for — and the caller then reads cell by cell, so a bad value fails a query only if
 * something actually reads it.
 */
public interface NumericArrays {

    /** Whole numbers, empty cells as 0; null when some cell is not a whole number. */
    long[] longValues();

    /** Doubles, empty cells as NaN; null when some cell is not a number. */
    double[] doubleValues();
}
