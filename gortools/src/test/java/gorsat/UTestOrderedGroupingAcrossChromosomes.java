package gorsat;

import org.gorpipe.test.utils.FileTestUtils;
import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;

/**
 * -ordered with a numeric bin: a -gc value that ends one chromosome and starts the next is two groups,
 * because different chromosomes are different bins. GROUP, GRANNO, ATMAX and ATMIN must give the same
 * result with and without -ordered.
 */
public class UTestOrderedGroupingAcrossChromosomes {

    @Rule
    public TemporaryFolder workDir = new TemporaryFolder();

    private String groupFile() throws IOException {
        File file = FileTestUtils.createTempFile(workDir.getRoot(), "o.gor",
                "Chrom\tPos\tG\tV\n" +
                        "chr1\t100\ta\t1\n" +
                        "chr1\t300\tb\t2\n" +
                        "chr2\t100\tb\t4\n" +
                        "chr2\t200\tc\t8\n");
        return file.getAbsolutePath();
    }

    private String atFile() throws IOException {
        File file = FileTestUtils.createTempFile(workDir.getRoot(), "at.gor",
                "Chrom\tPos\tG\tV\tL\n" +
                        "chr1\t100\ta\t3\tr1\n" +
                        "chr1\t200\ta\t8\tr2\n" +
                        "chr1\t300\tb\t5\tr3\n" +
                        "chr2\t100\tb\t1\tr4\n" +
                        "chr2\t200\tb\t6\tr5\n" +
                        "chr2\t300\tc\t2\tr6\n");
        return file.getAbsolutePath();
    }

    @Test
    public void groupOrderedKeepsAGroupPerChromosome() throws IOException {
        String file = groupFile();
        String expected = "Chrom\tbpStart\tbpStop\tG\tallCount\tsum_V\n" +
                "chr1\t0\t1000\ta\t1\t1\n" +
                "chr1\t0\t1000\tb\t1\t2\n" +
                "chr2\t0\t1000\tb\t1\t4\n" +
                "chr2\t0\t1000\tc\t1\t8\n";
        Assert.assertEquals(expected, TestUtils.runGorPipe("gor " + file + " | GROUP 1000 -gc G -ic V -count -sum -ordered"));
        Assert.assertEquals(expected, TestUtils.runGorPipe("gor " + file + " | GROUP 1000 -gc G -ic V -count -sum"));
    }

    @Test
    public void grannoOrderedKeepsAGroupPerChromosome() throws IOException {
        String file = groupFile();
        String expected = "Chrom\tPos\tG\tV\tallCount\tsum_V\n" +
                "chr1\t100\ta\t1\t1\t1\n" +
                "chr1\t300\tb\t2\t1\t2\n" +
                "chr2\t100\tb\t4\t1\t4\n" +
                "chr2\t200\tc\t8\t1\t8\n";
        Assert.assertEquals(expected, TestUtils.runGorPipe("gor " + file + " | GRANNO 1000 -gc G -ic V -count -sum -ordered"));
        Assert.assertEquals(expected, TestUtils.runGorPipe("gor " + file + " | GRANNO 1000 -gc G -ic V -count -sum"));
    }

    @Test
    public void atMinOrderedKeepsAGroupPerChromosome() throws IOException {
        String file = atFile();
        String expected = "Chrom\tPos\tG\tV\tL\n" +
                "chr1\t100\ta\t3\tr1\n" +
                "chr1\t300\tb\t5\tr3\n" +
                "chr2\t100\tb\t1\tr4\n" +
                "chr2\t300\tc\t2\tr6\n";
        Assert.assertEquals(expected, TestUtils.runGorPipe("gor " + file + " | ATMIN 1000 V -gc G -ordered"));
        Assert.assertEquals(expected, TestUtils.runGorPipe("gor " + file + " | ATMIN 1000 V -gc G"));
    }

    @Test
    public void atMaxOrderedKeepsAGroupPerChromosome() throws IOException {
        String file = atFile();
        String expected = "Chrom\tPos\tG\tV\tL\n" +
                "chr1\t200\ta\t8\tr2\n" +
                "chr1\t300\tb\t5\tr3\n" +
                "chr2\t200\tb\t6\tr5\n" +
                "chr2\t300\tc\t2\tr6\n";
        Assert.assertEquals(expected, TestUtils.runGorPipe("gor " + file + " | ATMAX 1000 V -gc G -ordered"));
        Assert.assertEquals(expected, TestUtils.runGorPipe("gor " + file + " | ATMAX 1000 V -gc G"));
    }

    @Test
    public void pivotOrderedIsUnchanged() throws IOException {
        File file = FileTestUtils.createTempFile(workDir.getRoot(), "p.gor",
                "Chrom\tPos\tG\tP\tV\n" +
                        "chr1\t100\tb\tx\t1\n" +
                        "chr1\t100\tb\ty\t2\n" +
                        "chr2\t100\tb\tx\t3\n" +
                        "chr2\t100\tb\ty\t4\n");
        String expected = "Chrom\tPos\tG\tx_V\ty_V\n" +
                "chr1\t100\tb\t1\t2\n" +
                "chr2\t100\tb\t3\t4\n";
        Assert.assertEquals(expected, TestUtils.runGorPipe("gor " + file.getAbsolutePath() + " | PIVOT P -gc G -v x,y -ordered"));
    }
}
