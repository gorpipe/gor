package org.gorpipe.compat;

import org.junit.Assert;
import org.junit.Test;

public class UTestOutputComparison {

    private static final String H = "Chrom\tPos\tX\n";

    @Test
    public void exactByDefault() {
        Assert.assertTrue(OutputComparison.equal(H + "chr1\t1\t0.1\n", H + "chr1\t1\t0.1\n", 0));
        Assert.assertFalse(OutputComparison.equal(H + "chr1\t1\t0.30000000000000004\n", H + "chr1\t1\t0.3\n", 0));
    }

    @Test
    public void floatsWithinTheToleranceAreEqual() {
        Assert.assertTrue(OutputComparison.equal(H + "chr1\t1\t0.30000000000000004\n", H + "chr1\t1\t0.3\n", 1e-9));
        Assert.assertTrue(OutputComparison.equal(H + "chr1\t1\t1.0E-5\n", H + "chr1\t1\t1e-05\n", 1e-9));
        Assert.assertFalse(OutputComparison.equal(H + "chr1\t1\t0.31\n", H + "chr1\t1\t0.3\n", 1e-9));
    }

    @Test
    public void numbersThatAreNotBothFloatsMustMatchExactly() {
        // 3 against 3.0 (CATCH) and 007 against 7 (WRITE -c) are findings, not formatting.
        Assert.assertFalse(OutputComparison.equal(H + "chr1\t1\t3.0\n", H + "chr1\t1\t3\n", 1e-9));
        Assert.assertFalse(OutputComparison.equal(H + "chr1\t1\t007\n", H + "chr1\t1\t7\n", 1e-9));
        Assert.assertFalse(OutputComparison.equal(H + "chr1\t2\t0.5\n", H + "chr1\t1\t0.5\n", 1e-9));
    }

    @Test
    public void nanAndInfinityMatchOnlyThemselvesAndShapeStillCounts() {
        Assert.assertTrue(OutputComparison.equal(H + "chr1\t1\tNaN\n", H + "chr1\t1\tNaN\n", 1e-9));
        Assert.assertFalse(OutputComparison.equal(H + "chr1\t1\tNaN\n", H + "chr1\t1\t0.0\n", 1e-9));
        Assert.assertFalse(OutputComparison.equal(H + "chr1\t1\t0.5\n", H + "chr1\t1\t0.5\nchr1\t2\t0.5\n", 1e-9));
        Assert.assertFalse(OutputComparison.equal("Chrom\tPos\tY\nchr1\t1\t0.5\n", H + "chr1\t1\t0.5\n", 1e-9));
    }
}
