package org.gorpipe.gornew.physical.expr;

import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.ConstantColumn;
import org.gorpipe.gornew.api.DoubleColumn;
import org.gorpipe.gornew.api.IntColumn;
import org.gorpipe.gornew.api.LongColumn;

/**
 * Recognising the column shapes an expression can evaluate as a loop over an array.
 *
 * Every column is read through {@link ColumnVector}, which is what lets one operator serve several
 * row models — but an interface call per cell is the wrong price for {@code where Count > 500}
 * over a million rows, where the values are already sitting in an {@code int[]}. These helpers say
 * when a column is exactly that, so the caller can take a typed loop and fall back to the general
 * path otherwise.
 *
 * A column with nulls is deliberately not offered: the fast paths exist to be branch-free, and a
 * null check per row puts the branch back. Genomic columns are mostly dense, so the fast path is
 * the common one.
 */
final class Columnar {

    private Columnar() {}

    /** The values of a dense int column, or null when it is not one. */
    static int[] denseInts(ColumnVector v) {
        return v instanceof IntColumn c && !c.anyNull() ? c.values() : null;
    }

    /** The values of a dense long column, or null when it is not one. */
    static long[] denseLongs(ColumnVector v) {
        return v instanceof LongColumn c && !c.anyNull() ? c.values() : null;
    }

    /** The values of a dense double column, or null when it is not one. */
    static double[] denseDoubles(ColumnVector v) {
        return v instanceof DoubleColumn c && !c.anyNull() ? c.values() : null;
    }

    /** True when every row of the column holds the same non-null value — a literal, typically. */
    static boolean isConstant(ColumnVector v) {
        return v instanceof ConstantColumn && v.size() > 0 && !v.isNull(0);
    }
}
