package gorsat;

import org.gorpipe.test.utils.FileTestUtils;
import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;

/**
 * GTLD -calc: D' uses Lewontin's Dmax (min(p1q1,(1-p1)(1-q1)) for D&lt;0), and -calc on its own sums the
 * LD_g counts of all rows for the same variant pair (the PARTGOR recipe) before calculating.
 */
public class UTestGtLdCalc {

    @Rule
    public TemporaryFolder workDir = new TemporaryFolder();

    @Test
    public void dPrimeOfNegativeDUsesLewontinDmax() throws IOException {
        File file = FileTestUtils.createTempFile(workDir.getRoot(), "geno.gor",
                "Chrom\tPos\tRef\tAlt\tvalues\n" +
                        "chr1\t100\tA\tG\t00220022\n" +
                        "chr1\t110\tC\tT\t01210320\n" +
                        "chr1\t210\tG\tA\t20002111\n");
        String query = "gor " + file.getAbsolutePath() + " | GTLD -sum -calc -f 100 | where posx != pos or pos = 100"
                + " | hide LD_g00-LD_g22 | sort 1 -c Posx:n";
        String expected = "Chrom\tPos\tRef\tAlt\tdistance\tPosx\tRefx\tAltx\tLD_D\tLD_Dp\tLD_r\n" +
                "chr1\t100\tA\tG\t0\t100\tA\tG\t0.2500\t1.0000\t1.0000\n" +
                "chr1\t100\tA\tG\t10\t110\tC\tT\t0.1122\t0.6111\t0.4583\n" +
                "chr1\t110\tC\tT\t-10\t100\tA\tG\t0.1122\t0.6111\t0.4583\n" +
                "chr1\t110\tC\tT\t100\t210\tG\tA\t-0.1122\t-0.6111\t-0.4583\n" +
                "chr1\t210\tG\tA\t-100\t110\tC\tT\t-0.1122\t-0.6111\t-0.4583\n";
        Assert.assertEquals(expected, TestUtils.runGorPipe(query));
    }

    @Test
    public void calcSumsPartitionCountsBeforeCalculating() throws IOException {
        File file = FileTestUtils.createTempFile(workDir.getRoot(), "parts.gor",
                "Chrom\tPos\tRef\tAlt\tdistance\tPosx\tRefx\tAltx\tLD_g00\tLD_g10\tLD_g20\tLD_g01\tLD_g11\tLD_g21\tLD_g02\tLD_g12\tLD_g22\n" +
                        "chr1\t100\tA\tG\t10\t110\tC\tT\t1\t0\t0\t1\t0\t1\t0\t0\t1\n" +
                        "chr1\t100\tA\tG\t10\t110\tC\tT\t1\t0\t1\t0\t0\t0\t0\t0\t1\n" +
                        "chr1\t110\tC\tT\t100\t210\tG\tA\t0\t2\t1\t0\t0\t0\t1\t0\t0\n" +
                        "chr1\t110\tC\tT\t100\t210\tG\tA\t0\t0\t0\t1\t0\t1\t1\t0\t0\n");
        String expected = "Chrom\tPos\tRef\tAlt\tdistance\tPosx\tRefx\tAltx\tLD_D\tLD_Dp\tLD_r\n" +
                "chr1\t100\tA\tG\t10\t110\tC\tT\t0.1122\t0.6111\t0.4583\n" +
                "chr1\t110\tC\tT\t100\t210\tG\tA\t-0.1122\t-0.6111\t-0.4583\n";
        Assert.assertEquals(expected,
                TestUtils.runGorPipe("gor " + file.getAbsolutePath() + " | GTLD -calc | hide LD_g00-LD_g22"));
    }

    @Test
    public void calcSumsCountsWhenColumnsFollowTheCounts() throws IOException {
        File file = FileTestUtils.createTempFile(workDir.getRoot(), "partsx.gor",
                "Chrom\tPos\tRef\tAlt\tdistance\tPosx\tRefx\tAltx\tLD_g00\tLD_g10\tLD_g20\tLD_g01\tLD_g11\tLD_g21\tLD_g02\tLD_g12\tLD_g22\tTag\n" +
                        "chr1\t100\tA\tG\t10\t110\tC\tT\t1\t0\t0\t1\t0\t1\t0\t0\t1\tt\n" +
                        "chr1\t100\tA\tG\t10\t110\tC\tT\t1\t0\t1\t0\t0\t0\t0\t0\t1\tt\n");
        String expected = "Chrom\tPos\tRef\tAlt\tdistance\tPosx\tRefx\tAltx\tTag\tLD_D\tLD_Dp\tLD_r\n" +
                "chr1\t100\tA\tG\t10\t110\tC\tT\tt\t0.1122\t0.6111\t0.4583\n";
        Assert.assertEquals(expected,
                TestUtils.runGorPipe("gor " + file.getAbsolutePath() + " | GTLD -calc | hide LD_g00-LD_g22"));
    }
}
