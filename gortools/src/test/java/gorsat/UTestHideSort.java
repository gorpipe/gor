package gorsat;

import org.gorpipe.test.utils.FileTestUtils;
import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;

/**
 * HIDE -sort hides the listed columns and puts the remaining ones (after Chrom and Pos) in alphabetical order.
 */
public class UTestHideSort {

    @Rule
    public TemporaryFolder workDir = new TemporaryFolder();

    private static final String CONTENT = "Chrom\tPos\tzeta\tBeta\talpha\tMid\n" +
            "chr1\t100\tz1\tb1\ta1\tm1\n" +
            "chr2\t50\tz2\tb2\ta2\tm2\n";

    @Test
    public void hideSortHidesTheColumnAndSortsTheRest() throws IOException {
        File file = FileTestUtils.createTempFile(workDir.getRoot(), "c.gor", CONTENT);
        String expected = "Chrom\tPos\tBeta\tMid\tzeta\n" +
                "chr1\t100\tb1\tm1\tz1\n" +
                "chr2\t50\tb2\tm2\tz2\n";
        Assert.assertEquals(expected, TestUtils.runGorPipe("gor " + file.getAbsolutePath() + " | HIDE alpha -sort"));
    }

    @Test
    public void hideSortInNor() throws IOException {
        File file = FileTestUtils.createTempFile(workDir.getRoot(), "c.tsv", "#" + CONTENT);
        String expected = "ChromNOR\tPosNOR\tBeta\tChrom\tMid\tPos\tzeta\n" +
                "chrN\t0\tb1\tchr1\tm1\t100\tz1\n" +
                "chrN\t0\tb2\tchr2\tm2\t50\tz2\n";
        Assert.assertEquals(expected, TestUtils.runGorPipe("nor " + file.getAbsolutePath() + " | HIDE alpha -sort"));
    }

    @Test
    public void selectSortIsUnchanged() throws IOException {
        File file = FileTestUtils.createTempFile(workDir.getRoot(), "c.gor", CONTENT);
        String expected = "Chrom\tPos\talpha\tBeta\tMid\tzeta\n" +
                "chr1\t100\ta1\tb1\tm1\tz1\n" +
                "chr2\t50\ta2\tb2\tm2\tz2\n";
        Assert.assertEquals(expected, TestUtils.runGorPipe("gor " + file.getAbsolutePath() + " | SELECT 1,2,alpha -sort"));
    }
}
