package org.gorpipe.gornew;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Random;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

/**
 * The hand-rolled index sort. It replaced the JDK's stable sort over row objects, so it has to be
 * both correct and stable — SORT's output order depends on it.
 */
public class IndexSortTest {

    /** Sorts indexes by the value they point at, exposing the package-private sort via reflection-free access. */
    private static int[] sortByKey(int[] keys) {
        int[] idx = new int[keys.length];
        for (int i = 0; i < idx.length; i++) idx[i] = i;
        org.gorpipe.gornew.physical.IndexSortTestAccess.sort(idx, idx.length,
                (a, b) -> Integer.compare(keys[a], keys[b]));
        return idx;
    }

    @Test
    public void sortsEmptyAndSingle() {
        assertArrayEquals(new int[0], sortByKey(new int[0]));
        assertArrayEquals(new int[]{0}, sortByKey(new int[]{7}));
    }

    @Test
    public void sortsAscending() {
        int[] order = sortByKey(new int[]{5, 1, 4, 2, 3});
        assertArrayEquals(new int[]{1, 3, 4, 2, 0}, order);
    }

    @Test
    public void isStableForEqualKeys() {
        // Every key equal: the permutation must be the identity.
        int[] keys = new int[64];
        int[] order = sortByKey(keys);
        for (int i = 0; i < keys.length; i++) {
            assertEquals("index " + i + " moved", i, order[i]);
        }
    }

    @Test
    public void isStableAcrossDuplicateGroups() {
        int[] keys = {2, 1, 2, 1, 2, 1};
        int[] order = sortByKey(keys);
        // The three 1s keep their relative order, then the three 2s keep theirs.
        assertArrayEquals(new int[]{1, 3, 5, 0, 2, 4}, order);
    }

    @Test
    public void matchesAStableReferenceSortOnRandomInput() {
        Random rnd = new Random(11);
        for (int trial = 0; trial < 40; trial++) {
            int n = rnd.nextInt(200);
            int[] keys = new int[n];
            // Few distinct values, so ties are common and stability is actually exercised.
            for (int i = 0; i < n; i++) keys[i] = rnd.nextInt(5);

            List<Integer> reference = new ArrayList<>();
            for (int i = 0; i < n; i++) reference.add(i);
            reference.sort(Comparator.comparingInt(i -> keys[i]));

            int[] actual = sortByKey(keys);
            for (int i = 0; i < n; i++) {
                assertEquals("trial " + trial + " position " + i,
                        reference.get(i).intValue(), actual[i]);
            }
        }
    }

    @Test
    public void handlesSizesAroundThePowerOfTwoBoundaries() {
        Random rnd = new Random(3);
        for (int n : new int[]{2, 3, 4, 5, 7, 8, 9, 15, 16, 17, 1023, 1024, 1025}) {
            int[] keys = new int[n];
            for (int i = 0; i < n; i++) keys[i] = rnd.nextInt(1000);
            int[] order = sortByKey(keys);
            assertEquals(n, order.length);
            for (int i = 1; i < n; i++) {
                assertEquals("not sorted at " + i + " for n=" + n,
                        true, keys[order[i - 1]] <= keys[order[i]]);
            }
        }
    }
}
