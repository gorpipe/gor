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
 * ENGKNOW-4385: how GOR reads .gord dictionaries, pinned before the read moves from the engine (GorOptions) into the
 * driver framework.  Every case here passed on the engine path; they must pass unchanged on the driver path.
 */
public class UTestGordReadBehaviour {

    @Rule
    public TemporaryFolder workDir = new TemporaryFolder();
    private Path root;

    @Before
    public void setUp() throws IOException {
        root = workDir.getRoot().toPath();
        write("a.gor", "Chrom\tPos\tval\nchr1\t1\ta\nchr2\t1\ta2\n");
        write("b.gor", "Chrom\tPos\tval\nchr1\t2\tb\n");
        write("c.gor", "Chrom\tPos\tval\nchr1\t3\tc\n");
        // Bucket: source column inside the file, rows for A and for the deleted entry D.
        write("bk.gor", "Chrom\tPos\tval\tPN\nchr1\t1\ta\tA\nchr1\t4\td\tD\nchr2\t1\ta2\tA\n");

        write("t.gord", "## SOURCE_COLUMN=PN\na.gor\tA\nb.gor\tB\n");
        write("untagged.gord", "a.gor\nb.gor\n");
        write("ranged.gord", "a.gor\tA\tchr1\t0\tchr2\t1000\nmissing_chr3.gor\tX\tchr3\t0\tchr3\t1000\n");
        write("nested.gord", "## SOURCE_COLUMN=PN\nt.gord\nc.gor\tC\n");
        write("bucketed.gord", "## SOURCE_COLUMN=PN\na.gor|bk.gor\tA\nd.gor|D|bk.gor\tD\nb.gor\tB\n");
        write("noactive.gord", "## COLUMNS=Chrom,Pos,val\nd.gor|D|bk.gor\tD\n");
        write("nolinefilter.gord", "## SOURCE_COLUMN=PN\n## LINE_FILTER=false\na.gor\tA\nb.gor\tB\n");
    }

    private void write(String name, String content) throws IOException {
        Files.writeString(root.resolve(name), content);
    }

    private String run(String query) {
        return TestUtils.runGorPipe(query, root.toString(), false);
    }

    private String error(String query) {
        try {
            String out = run(query);
            return "no error: " + out;
        } catch (Exception e) {
            return e.getMessage().split("\n")[0];
        }
    }

    @Test
    public void tagged() {
        Assert.assertEquals("Chrom\tPos\tval\tPN\nchr1\t1\ta\tA\nchr1\t2\tb\tB\nchr2\t1\ta2\tA\n", run("gor t.gord"));
    }

    @Test
    public void taggedPgor() {
        Assert.assertEquals(run("gor t.gord"), run("pgor t.gord"));
    }

    @Test
    public void taggedWithPlainFile() {
        Assert.assertEquals("Chrom\tPos\tval\tPN\nchr1\t1\ta\tA\nchr1\t2\tb\tB\nchr1\t3\tc\tc.gor\nchr2\t1\ta2\tA\n",
                run("gor t.gord c.gor"));
    }

    @Test
    public void plainFileWithTagged() {
        Assert.assertEquals(run("gor t.gord c.gor"), run("gor c.gor t.gord"));
    }

    @Test
    public void sourceColumnOption() {
        Assert.assertEquals("Chrom\tPos\tval\tX\nchr1\t1\ta\tA\nchr1\t2\tb\tB\nchr2\t1\ta2\tA\n", run("gor -s X t.gord"));
    }

    @Test
    public void tagFilter() {
        Assert.assertEquals("Chrom\tPos\tval\tPN\nchr1\t2\tb\tB\n", run("gor -f B t.gord"));
    }

    @Test
    public void silentTagFilterNoMatch() {
        Assert.assertEquals("Chrom\tPos\tval\tPN\n", run("gor -fs -f Z t.gord"));
    }

    @Test
    public void tagFilterNoMatch() {
        Assert.assertTrue(error("gor -f Z t.gord"), error("gor -f Z t.gord").contains("Following are not in dictionary Z"));
    }

    @Test
    public void noLineFilter() {
        Assert.assertEquals("Chrom\tPos\tval\nchr1\t2\tb\n", run("gor -nf -f B t.gord"));
    }

    @Test
    public void untagged() {
        Assert.assertEquals("Chrom\tPos\tval\nchr1\t1\ta\nchr1\t2\tb\nchr2\t1\ta2\n", run("gor untagged.gord"));
    }

    @Test
    public void rangeSkipsEntriesOutsideIt() {
        // The chr3 entry does not exist: it must not be opened for a chr1 query.
        Assert.assertEquals("Chrom\tPos\tval\tSource\nchr1\t1\ta\tA\n", run("gor -p chr1 ranged.gord"));
    }

    @Test
    public void nested() {
        Assert.assertEquals("Chrom\tPos\tval\tPN\nchr1\t1\ta\tA\nchr1\t2\tb\tB\nchr1\t3\tc\tC\nchr2\t1\ta2\tA\n",
                run("gor nested.gord"));
    }

    @Test
    public void bucketHidesDeletedEntry() {
        Assert.assertEquals("Chrom\tPos\tval\tPN\nchr1\t1\ta\tA\nchr1\t2\tb\tB\nchr2\t1\ta2\tA\n", run("gor bucketed.gord"));
    }

    @Test
    public void bucketTagFilter() {
        Assert.assertEquals("Chrom\tPos\tval\tPN\nchr1\t1\ta\tA\nchr2\t1\ta2\tA\n", run("gor -f A bucketed.gord"));
    }

    @Test
    public void bucketNoBucketAccess() {
        Assert.assertEquals(run("gor bucketed.gord"), run("gor -Y bucketed.gord"));
    }

    @Test
    public void noActiveEntriesUsesColumnsHeader() {
        Assert.assertEquals("Chrom\tPos\tval\n", run("gor noactive.gord"));
    }

    @Test
    public void lineFilterOffInHeader() {
        Assert.assertEquals(run("gor -nf -f B t.gord"), run("gor -f B nolinefilter.gord"));
    }

    @Test
    public void missingDictionary() {
        Assert.assertTrue(error("gor missing.gord"), error("gor missing.gord").contains("missing.gord"));
    }

    @Test
    public void serverMode() {
        Assert.assertEquals(run("gor t.gord"), TestUtils.runGorPipe("gor t.gord", root.toString(), true));
    }

    @Test
    public void serverModeRejectsDictionaryOutsideProject() throws IOException {
        Path outside = workDir.newFolder("outside").toPath().getParent().getParent().resolve("engknow4385_outside.gord");
        try {
            Files.writeString(outside, root.resolve("a.gor") + "\tA\n");
            String msg;
            try {
                TestUtils.runGorPipe("gor " + outside, root.toString(), true);
                msg = "no error";
            } catch (Exception e) {
                msg = e.getClass().getSimpleName() + ": " + e.getMessage();
            }
            Assert.assertNotEquals("no error", msg);
        } finally {
            Files.deleteIfExists(outside);
        }
    }
}
