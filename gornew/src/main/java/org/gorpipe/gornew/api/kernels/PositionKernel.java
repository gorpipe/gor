package org.gorpipe.gornew.api.kernels;

import org.gorpipe.gornew.api.ColumnVector;

/**
 * Reads a whole column of positions at once, so an operator that orders rows does not read the
 * same cell again for every comparison.
 *
 * MERGE and JOIN compare {@code (Chrom, Pos)} to decide which input to advance, and they compare
 * each row against whatever the other side currently holds — so a row's position is read several
 * times. Through {@link ColumnVector} that is an interface call each time, and on a column that
 * still holds the text it was read as it is a fresh parse of the same digits each time.
 *
 * Read once into an array, and the comparison is an array access. The model fills the array from
 * its own storage: a copy from a primitive array, or a walk of an Arrow buffer.
 */
public interface PositionKernel {

    /**
     * Fills {@code dst[i - from]} with the position of row {@code i}, for {@code [from, to)}.
     *
     * A null position is written as {@link #NULL_POSITION}, which callers treat as ordering before
     * every real position — the same as the row-at-a-time path does.
     *
     * @return false when the column is not one this kernel can read — a column that is not
     *         integral among them — so the caller falls back
     */
    boolean positions(ColumnVector column, int from, int to, long[] dst);

    /** What a null position reads as. Positions in a genomic file are never negative. */
    long NULL_POSITION = java.lang.Long.MIN_VALUE;
}
