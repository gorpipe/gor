package org.gorpipe.gornew.physical;

/**
 * A stable sort of row indexes.
 *
 * The JDK sorts an {@code int[]} only in natural order, and sorting {@code Integer[]} would box
 * every index — which is the allocation this exists to avoid. It is stable, which the in-memory
 * sort path relies on, and it uses two scratch arrays for the whole sort regardless of row count.
 *
 * It is a <em>natural</em> merge sort: it first finds the ascending runs already present and then
 * merges those, rather than starting from runs of one. Genomic input is usually already ordered or
 * nearly so, and a fixed bottom-up merge would pay all log n passes over it anyway — measurably
 * slower than the JDK's run-aware sort it replaced. Already-sorted input is one scan and no merges.
 */
final class IndexSort {

    /** Orders two rows by their indexes into whatever holds them. */
    interface Order {
        int compare(int rowA, int rowB);
    }

    private IndexSort() {}

    /** Sorts the first {@code n} entries of {@code idx} in place. */
    static void sort(int[] idx, int n, Order order) {
        if (n < 2) return;

        // Boundaries of the ascending runs already in the input, as offsets with a trailing n.
        int[] bounds = new int[n + 1];
        int nb = 0;
        bounds[nb++] = 0;
        for (int i = 1; i < n; i++) {
            if (order.compare(idx[i - 1], idx[i]) > 0) bounds[nb++] = i;
        }
        bounds[nb++] = n;
        if (nb == 2) return; // one run: already sorted

        int[] src = idx;
        int[] dst = new int[n];
        int[] nextBounds = new int[n + 1];

        while (nb > 2) {
            int out = 0;
            nextBounds[out++] = 0;
            int r = 0;
            // Merge runs pairwise; a trailing odd run is copied across untouched.
            while (r + 2 < nb) {
                int lo = bounds[r];
                int mid = bounds[r + 1];
                int hi = bounds[r + 2];
                merge(src, dst, lo, mid, hi, order);
                nextBounds[out++] = hi;
                r += 2;
            }
            if (r + 1 < nb) {
                int lo = bounds[r];
                int hi = bounds[r + 1];
                System.arraycopy(src, lo, dst, lo, hi - lo);
                nextBounds[out++] = hi;
            }

            int[] swapArray = src;
            src = dst;
            dst = swapArray;
            int[] swapBounds = bounds;
            bounds = nextBounds;
            nextBounds = swapBounds;
            nb = out;
        }

        if (src != idx) System.arraycopy(src, 0, idx, 0, n);
    }

    private static void merge(int[] src, int[] dst, int lo, int mid, int hi, Order order) {
        int i = lo;
        int j = mid;
        int k = lo;
        while (i < mid && j < hi) {
            // Taking the left run on a tie is what makes this stable.
            dst[k++] = order.compare(src[i], src[j]) <= 0 ? src[i++] : src[j++];
        }
        while (i < mid) dst[k++] = src[i++];
        while (j < hi) dst[k++] = src[j++];
    }
}
