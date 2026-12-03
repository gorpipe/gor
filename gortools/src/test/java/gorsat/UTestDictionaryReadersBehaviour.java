package gorsat;

import org.junit.Assert;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * ENGKNOW-4385: the last readers of dictionary files outside the table classes (partgor -dict, inline dictionary lines
 * in gor), pinned before they move to the table classes.
 */
public class UTestDictionaryReadersBehaviour {

    @Rule
    public TemporaryFolder workDir = new TemporaryFolder();
    private Path root;

    @Before
    public void setUp() throws IOException {
        root = workDir.getRoot().toPath();
        write("a.gor", "Chrom\tPos\tval\nchr1\t1\ta\n");
        write("b.gor", "Chrom\tPos\tval\nchr1\t2\tb\n");
        write("c.gor", "Chrom\tPos\tval\nchr1\t3\tc\n");
        write("bk1.gor", "Chrom\tPos\tval\tPN\nchr1\t1\ta\tA\nchr1\t2\tb\tB\n");
        // A and B in bucket bk1, D deleted from it, C without a bucket.
        write("bucketed.gord", "a.gor|bk1.gor\tA\nb.gor|bk1.gor\tB\nd.gor|D|bk1.gor\tD\nc.gor\tC\n");
        write("headers.gord", "## SOURCE_COLUMN=PN\n#File\tPN\na.gor|bk1.gor\tA\nb.gor|bk1.gor\tB\nc.gor\tC\n");
        write("multitag.gord", "a.gor\tA\tchr1\t0\tchr1\t1000\tT1,T2\nb.gor\tB\tchr1\t0\tchr1\t1000\tT3\nc.gor\tC\tchr1\t0\tchr1\t1000\tT1,T2\n");
    }

    private void write(String name, String content) throws IOException {
        Files.writeString(root.resolve(name), content);
    }

    private String run(String query) {
        return TestUtils.runGorPipe(query, root.toString(), false);
    }

    private String partitions(String dict) {
        return partitions(dict, "");
    }

    /** The partitions' tag lists, sorted (one row per partition). */
    private String partitions(String dict, String options) {
        String out = run("create #x = partgor -dict " + dict + " " + options + " <(gorrow chr1,1,1| calc x \"#{tags:q}\");gor [#x]");
        return java.util.Arrays.stream(out.split("\n")).skip(1).map(l -> l.substring(l.lastIndexOf('\t') + 1)).sorted()
                .collect(java.util.stream.Collectors.joining(" | "));
    }

    @Test
    public void partgorBuckets() {
        Assert.assertEquals("'A','B' | 'C'", partitions("bucketed.gord"));
    }

    @Test
    public void partgorTagFilter() {
        Assert.assertEquals("'A' | 'C'", partitions("bucketed.gord", "-f A,C"));
    }

    @Test
    public void partgorHeaderLines() {
        // Changed with ENGKNOW-4385: failed ("Dictionary does only have one column and no tags") because only the
        // first line was taken as the header.
        Assert.assertEquals("'A','B' | 'C'", partitions("headers.gord"));
    }

    @Test
    public void partgorMultiTag() {
        Assert.assertEquals("'T1','T2' | 'T3'", partitions("multitag.gord"));
    }

    @Test
    public void inlineDictionaryLines() {
        Assert.assertEquals("Chrom\tPos\tval\tSource\nchr1\t1\ta\tA\nchr1\t2\tb\tB\n", run("gor a.gor\tA b.gor\tB"));
        Assert.assertEquals("Chrom\tPos\tval\tSource\nchr1\t2\tb\tB\n", run("gor -f B a.gor\tA b.gor\tB"));
        Assert.assertEquals("Chrom\tPos\tval\tSource\nchr1\t2\tb\tB\n",
                run("gor -p chr1:2-3 a.gor\tA\tchr1\t0\tchr1\t1 b.gor\tB\tchr1\t2\tchr1\t5"));
    }
}
