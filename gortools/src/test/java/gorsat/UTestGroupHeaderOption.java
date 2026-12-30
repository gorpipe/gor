package gorsat;

import org.gorpipe.test.utils.FileTestUtils;
import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;

/**
 * GROUP -h and GRANNO -h must not leave the input header over rows of another width.
 */
public class UTestGroupHeaderOption {

    @Rule
    public TemporaryFolder workDir = new TemporaryFolder();

    @Test
    public void groupHeaderDescribesTheGroupRows() throws IOException {
        File file = FileTestUtils.createTempFile(workDir.getRoot(), "g.gor",
                "Chrom\tPos\tG\tV\n" +
                        "chr1\t100\ta\t4\n" +
                        "chr1\t200\tb\t1\n" +
                        "chr2\t100\ta\t5\n");
        String expected = "Chrom\tbpStart\tbpStop\tallCount\n" +
                "chr1\t0\t1000\t2\n" +
                "chr2\t0\t1000\t1\n";
        Assert.assertEquals(expected, TestUtils.runGorPipe("gor " + file.getAbsolutePath() + " | GROUP 1000 -count -h"));
    }

    @Test
    public void grannoHeaderDescribesTheAnnotatedRows() throws IOException {
        File file = FileTestUtils.createTempFile(workDir.getRoot(), "a.gor",
                "Chrom\tPos\tS\n" +
                        "chr1\t100\tx\n" +
                        "chr1\t200\ty\n" +
                        "chr2\t100\tz\n");
        String expected = "Chrom\tPos\tS\tallCount\n" +
                "chr1\t100\tx\t2\n" +
                "chr1\t200\ty\t2\n" +
                "chr2\t100\tz\t1\n";
        Assert.assertEquals(expected, TestUtils.runGorPipe("gor " + file.getAbsolutePath() + " | GRANNO 1000 -count -h"));
    }
}
