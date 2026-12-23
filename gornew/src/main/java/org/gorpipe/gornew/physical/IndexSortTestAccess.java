package org.gorpipe.gornew.physical;

/**
 * Opens {@link IndexSort} to tests outside this package.
 *
 * The sort is an implementation detail of SORT and stays package-private, but it is hand-rolled
 * and its stability is load-bearing, so it is worth testing directly rather than only through
 * whole queries.
 */
public final class IndexSortTestAccess {

    private IndexSortTestAccess() {}

    public static void sort(int[] idx, int n, java.util.function.IntBinaryOperator order) {
        IndexSort.sort(idx, n, order::applyAsInt);
    }
}
