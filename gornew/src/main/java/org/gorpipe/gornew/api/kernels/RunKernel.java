package org.gorpipe.gornew.api.kernels;

import org.gorpipe.gornew.api.ColumnVector;

/**
 * Finds how far a run of equal values extends, so an operator can work a run at a time.
 *
 * Genomic data is sorted, so a column like Chrom holds long stretches of one value. Asking the
 * column for each row's value to notice that costs a comparison per row — and under Arrow it costs
 * a String per row, since that is what {@code getString} has to build. A model can compare its own
 * storage instead: bytes against bytes, or a reference against a reference.
 */
public interface RunKernel {

    /**
     * The end, exclusive, of the run of values equal to the one at {@code from}.
     *
     * Never returns {@code from}: a run is at least one row long. Nulls compare equal to each
     * other and unequal to everything else.
     */
    int runEnd(ColumnVector column, int from, int to);
}
