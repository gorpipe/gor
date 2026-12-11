package org.gorpipe.gornew.api.kernels;

import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.RecordBatch;

/**
 * Hashes and compares a row's grouping columns without materializing them.
 *
 * GROUP with {@code -gc} looks a row's key up in a map for every row, and the values it looks up
 * with were built as Strings — one per key column per row, of which all but the first of each
 * group are thrown away immediately. Under a model that does not hold Strings, building them is
 * pure loss; under one that does, only a column keeping its text as bytes has to build anything.
 *
 * So a row is hashed and compared where it lies, and a key is only built when a group is new.
 *
 * <h2>The contract that matters</h2>
 * {@link #hashRow} must return exactly what hashing the materialized values returns —
 * {@code Arrays.hashCode} of the values, with a null value counting as the empty string, which is
 * how GROUP has always keyed its rows. A model that hashes bytes must therefore reproduce
 * {@link String#hashCode}. Getting this wrong would split one group into several rather than fail
 * outright, so the conformance suite compares grouped output across models.
 */
public interface KeyKernel {

    /** The hash of {@code row}'s values in {@code cols}. */
    int hashRow(RecordBatch batch, int row, int[] cols);

    /** Whether {@code row}'s values in {@code cols} equal {@code values}. */
    boolean rowMatches(RecordBatch batch, int row, int[] cols, String[] values);

    /** The hash of already-materialized key values, which {@link #hashRow} has to agree with. */
    static int hashValues(String[] values) {
        int result = 1;
        for (String value : values) {
            result = 31 * result + (value == null ? 0 : value.hashCode());
        }
        return result;
    }

    /** One value's hash, read through the column: {@link String#hashCode} over its characters. */
    static int hashCell(ColumnVector column, int row, StringBuilder scratch) {
        if (column.isNull(row)) return 0; // a null key counts as the empty string, whose hash is 0
        scratch.setLength(0);
        column.appendTo(scratch, row);
        int h = 0;
        for (int i = 0; i < scratch.length(); i++) {
            h = 31 * h + scratch.charAt(i);
        }
        return h;
    }
}
