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

    private String error(String query) {
        try {
            return "no error: " + run(query);
        } catch (Exception e) {
            return e.getMessage().split("\n")[0];
        }
    }

    private String partitionsError(String dict) {
        try {
            return "no error: " + partitions(dict);
        } catch (Exception e) {
            return e.getMessage().split("\n")[0];
        }
    }

    @Test
    public void partgorMissingDictionary() {
        String e = partitionsError("missing.gord");
        Assert.assertTrue(e, e.contains("Input source does not exist") && e.contains("missing.gord"));
    }

    @Test
    public void partgorEntryWithoutAlias() throws IOException {
        // Failed before ENGKNOW-4385 (ArrayIndexOutOfBoundsException); must not partition the entry as tag 'null'.
        write("noalias.gord", "a.gor\tA\nb.gor\n");
        String e = partitionsError("noalias.gord");
        Assert.assertTrue(e, e.contains("no alias") && e.contains("b.gor"));
    }

    @Test
    public void partgorTaggedEntryThenUntagged() throws IOException {
        // Failed before with ArrayIndexOutOfBoundsException; now names the entry (the mixed case is ENGKNOW-4447).
        write("mixedtags.gord", "a.gor\tA\tchr1\t0\tchr1\t1000\tT1\nb.gor\tB\n");
        String e = partitionsError("mixedtags.gord");
        Assert.assertTrue(e, e.contains("no tags") && e.contains("b.gor"));
    }

    @Test
    public void partgorTagsWithHeaderLine() throws IOException {
        // Changed with ENGKNOW-4385: partitions follow the tags (what -f filters on), not the aliases.  Before, tags
        // were used only when the first line, header included, had exactly 7 columns: here 'A','B'.
        write("tagheader.gord", "#File\tPN\na.gor\tA\tchr1\t0\tchr1\t1000\tT1,T2\nb.gor\tB\tchr1\t0\tchr1\t1000\tT3\n");
        Assert.assertEquals("'T1','T2' | 'T3'", partitions("tagheader.gord"));
    }

    @Test
    public void partgorTabSeparatedTags() throws IOException {
        // Changed with ENGKNOW-4385, as partgorTagsWithHeaderLine: 8-column lines gave 'A','B'.
        write("tabtags.gord", "a.gor\tA\tchr1\t0\tchr1\t1000\tT1\tT2\nb.gor\tB\tchr1\t0\tchr1\t1000\tT3\tT4\n");
        Assert.assertEquals("'T1','T2' | 'T3','T4'", partitions("tabtags.gord"));
    }

    @Test
    public void inlineLineErrorsNameTheLine() {
        String e = error("gor a.gor\tA\tchr1");
        Assert.assertTrue(e, e.contains("a.gor\tA\tchr1"));
        e = error("gor a.gor\tA\tchr1\tx\tchr1\t5");
        Assert.assertTrue(e, e.contains("a.gor\tA\tchr1\tx\tchr1\t5"));
    }

    @Test
    public void inlineLineAbsolutePath() throws IOException {
        // Changed with ENGKNOW-4385: an absolute path in an inline line failed ("Error parsing dictionary"), now read
        // like an absolute file name.  In server mode a path outside the project is refused as for a file name.
        Path outside = Files.createTempDirectory("outside");
        try {
            Files.writeString(outside.resolve("o.gor"), "Chrom\tPos\tval\nchr1\t9\to\n");
            String abs = outside.resolve("o.gor").toString();
            Assert.assertEquals("Chrom\tPos\tval\tSource\nchr1\t2\tb\tB\nchr1\t9\to\tO\n",
                    run("gor " + abs + "\tO b.gor\tB"));
            String plain = serverError("gor " + abs);
            String inline = serverError("gor " + abs + "\tO b.gor\tB");
            Assert.assertTrue(plain, plain.contains("File paths must be within project scope"));
            Assert.assertEquals(plain, inline);
        } finally {
            org.apache.commons.io.FileUtils.deleteDirectory(outside.toFile());
        }
    }

    private String serverError(String query) {
        try {
            return "no error: " + TestUtils.runGorPipe(query, root.toString(), true);
        } catch (Exception e) {
            return e.getMessage().split("\n")[0];
        }
    }

    @Test
    public void partgorDictionaryOutsideProjectInServerMode() throws IOException {
        // Refused for access, as other sources: not reported as missing.
        Path outside = Files.createTempDirectory("outside");
        try {
            Files.writeString(outside.resolve("o.gord"), "a.gor\tA\n");
            String dict = outside.resolve("o.gord").toString();
            String e;
            try {
                e = "no error: " + TestUtils.runGorPipe("create #x = partgor -dict " + dict
                        + " <(gorrow chr1,1,1| calc x \"#{tags:q}\");gor [#x]", root.toString(), true);
            } catch (Exception ex) {
                e = ex.getMessage().split("\n")[0];
            }
            Assert.assertTrue(e, e.contains("File paths must be within project scope"));
        } finally {
            org.apache.commons.io.FileUtils.deleteDirectory(outside.toFile());
        }
    }

    @Test
    public void inlineDictionaryLines() {
        Assert.assertEquals("Chrom\tPos\tval\tSource\nchr1\t1\ta\tA\nchr1\t2\tb\tB\n", run("gor a.gor\tA b.gor\tB"));
        Assert.assertEquals("Chrom\tPos\tval\tSource\nchr1\t2\tb\tB\n", run("gor -f B a.gor\tA b.gor\tB"));
        Assert.assertEquals("Chrom\tPos\tval\tSource\nchr1\t2\tb\tB\n",
                run("gor -p chr1:2-3 a.gor\tA\tchr1\t0\tchr1\t1 b.gor\tB\tchr1\t2\tchr1\t5"));
    }
}
