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
    public void linkToTargetNotNamedGord() throws IOException {
        // As for .nord: the reader is chosen from the name in the query, not from the link target's name.
        write("dict_v2.txt", "## SOURCE_COLUMN=PN\na.gor\tA\nb.gor\tB\n");
        write("odd.gord.link", root.resolve("dict_v2.txt") + "\n");
        String expected = run("gor t.gord");
        Assert.assertEquals(expected, run("gor odd.gord"));
        Assert.assertEquals(expected, run("gor odd.gord.link"));
        Assert.assertEquals(run("gor -f B t.gord"), run("gor -f B odd.gord"));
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
    public void silentTagFilterNoMatchWithoutLineFilter() {
        // The first entry is read for its header only: without the line filter nothing else drops its rows.
        Assert.assertEquals("Chrom\tPos\tval\n", run("gor -fs -f Z nolinefilter.gord"));
        Assert.assertEquals("Chrom\tPos\tval\n", run("gor -nf -fs -f Z t.gord"));
        Assert.assertEquals("Chrom\tPos\tval\n", run("pgor -nf -fs -f Z t.gord"));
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
    public void openEndedRange() {
        // A range with only a start chromosome is open-ended (no stop), as the legacy reader treated it.
        write2("openended.gord", "a.gor\tA\tchr1\t\t\t\n");
        Assert.assertEquals("Chrom\tPos\tval\tSource\nchr2\t1\ta2\tA\n", run("gor -p chr2 openended.gord"));
    }

    private void write2(String name, String content) {
        try {
            write(name, content);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    @Test
    public void nested() {
        Assert.assertEquals("Chrom\tPos\tval\tPN\nchr1\t1\ta\tA\nchr1\t2\tb\tB\nchr1\t3\tc\tC\nchr2\t1\ta2\tA\n",
                run("gor nested.gord"));
    }

    @Test
    public void untaggedOuterWithTaggedNestedAndPlainFile() throws IOException {
        // The nested dictionary's rows have a source column, so the outer one has it too: the plain file must get
        // the same column, not a second one.
        write("outer.gord", "t.gord\n");
        Assert.assertEquals(run("gor t.gord c.gor"), run("gor outer.gord c.gor"));
    }

    @Test
    public void untaggedOuterWithTaggedNestedNamesEntriesUniquely() throws IOException {
        // The nested dictionary brings a source column: the outer entries with the same file name get distinct sources.
        Files.createDirectories(root.resolve("x1"));
        Files.createDirectories(root.resolve("x2"));
        write("x1/x.gor", "Chrom\tPos\tval\nchr1\t5\tx1\n");
        write("x2/x.gor", "Chrom\tPos\tval\nchr1\t6\tx2\n");
        write("outer2.gord", "x1/x.gor\nx2/x.gor\nt.gord\n");
        String[] lines = run("gor outer2.gord").split("\n");
        String x1 = null, x2 = null;
        for (String line : lines) {
            String[] cols = line.split("\t");
            if (cols[2].equals("x1")) x1 = cols[3];
            if (cols[2].equals("x2")) x2 = cols[3];
        }
        Assert.assertNotNull(String.join("\n", lines), x1);
        Assert.assertNotEquals(String.join("\n", lines), x1, x2);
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
    public void bucketedWithPlainFile() {
        // Changed with ENGKNOW-4385: the plain file's rows were filtered on its last column with the dictionary's
        // tags (and dropped); the dictionary's tags now only apply to the dictionary.
        Assert.assertEquals("Chrom\tPos\tval\tPN\nchr1\t1\ta\tA\nchr1\t2\tb\tB\nchr1\t3\tc\tc.gor\nchr2\t1\ta2\tA\n",
                run("gor bucketed.gord c.gor"));
    }

    @Test
    public void untaggedWithTagged() {
        // Changed with ENGKNOW-4385: rows of the untagged dictionary get the dictionary's name as source (was each
        // entry's file name).
        String out = run("gor untagged.gord t.gord");
        Assert.assertTrue(out, out.startsWith("Chrom\tPos\tval\tPN\n"));
        Assert.assertTrue(out, out.contains("chr1\t1\ta\tuntagged.gord\n"));
        Assert.assertTrue(out, out.contains("chr1\t1\ta\tA\n"));
    }

    @Test
    public void tabSeparatedTags() throws IOException {
        // Tags in columns 7, 8, ... (tab separated): the entry is selected by them, rows are filtered on the alias.
        write("tabtags.gord", "a.gor\tA\tchr1\t0\tchr2\t1000\tT1\tT2\nb.gor\tB\tchr1\t0\tchr2\t1000\tT3\tT4\n");
        Assert.assertEquals("Chrom\tPos\tval\tSource\n", run("gor -f T1 tabtags.gord"));
        Assert.assertEquals("Chrom\tPos\tval\tSource\n", run("gor -f T3,T2 tabtags.gord"));
        Assert.assertTrue(error("gor -f A tabtags.gord"), error("gor -f A tabtags.gord").contains("Following are not in dictionary A"));
    }

    @Test
    public void emptyTagsColumnFiltersOnAlias() throws IOException {
        // Changed with ENGKNOW-4385: a Tags column that is present but empty means no tags, so the alias is the tag.
        // The legacy reader took the empty column as the tag "" and rejected the alias ("Following are not in
        // dictionary"; with -fs it returned no rows).  Table writers leave the column empty, e.g. in folder
        // dictionaries.
        write("emptytags.gord", "a.gor\tA\tchr1\t0\tchr2\t1000\t\nb.gor\tB\tchr1\t0\tchr2\t1000\t\n");
        Files.createDirectories(root.resolve("emptytagsfolder.gord"));
        write("emptytagsfolder.gord/thedict.gord",
                "## SERIAL = 1\n#File\tSource\tChrStart\tPosStart\tChrStop\tPosStop\tTags\n"
                        + "../a.gor\tA\tchr1\t0\tchr2\t1000\t\n../b.gor\tB\tchr1\t0\tchr2\t1000\t\n");
        for (String dictionary : new String[] {"emptytags.gord", "emptytagsfolder.gord"}) {
            Assert.assertEquals(dictionary, "Chrom\tPos\tval\tSource\nchr1\t1\ta\tA\nchr2\t1\ta2\tA\n",
                    run("gor -f A " + dictionary));
            Assert.assertEquals(dictionary, "Chrom\tPos\tval\tSource\nchr1\t2\tb\tB\n",
                    run("gor -fs -f Z,B " + dictionary));
            Assert.assertEquals(dictionary, "Chrom\tPos\tval\tSource\nchr1\t1\ta\tA\nchr1\t2\tb\tB\nchr2\t1\ta2\tA\n",
                    run("gor " + dictionary));
        }
    }

    @Test
    public void emptyTagFile() throws IOException {
        // An empty -ff file selects nothing (the legacy reader failed on a dictionary with deleted bucket entries).
        write("empty.txt", "");
        Assert.assertEquals("Chrom\tPos\tval\tPN\n", run("gor -ff empty.txt t.gord"));
        Assert.assertEquals("Chrom\tPos\tval\tPN\n", run("gor -ff empty.txt bucketed.gord"));
    }

    @Test
    public void emptyTagFileOnUntaggedDictionary() throws IOException {
        // Changed with ENGKNOW-4385: the legacy reader returned all rows of the first entry (it has no tag to filter
        // on); an empty tag set selects nothing.
        write("empty.txt", "");
        Assert.assertEquals("Chrom\tPos\tval\tSource\n", run("gor -ff empty.txt untagged.gord"));
    }

    @Test
    public void sameDictionaryFromTwoProjectRoots() throws IOException {
        // The table read in one project must not be reused with that project's paths in another.
        Path sub = Files.createDirectories(root.resolve("sub"));
        String expected = run("gor t.gord");
        Assert.assertEquals(expected, TestUtils.runGorPipe("gor " + root.resolve("t.gord"), sub.toString(), false));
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
