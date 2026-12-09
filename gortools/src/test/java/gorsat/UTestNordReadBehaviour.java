package gorsat;

import org.gorpipe.exceptions.GorResourceException;
import org.gorpipe.gor.driver.GorDriverFactory;
import org.gorpipe.gor.driver.meta.DictionarySourceReference;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * ENGKNOW-4385: how GOR reads .nord dictionaries, pinned before the read moves into the driver framework.  Every case
 * here passed before the move; they must pass unchanged after it.
 */
public class UTestNordReadBehaviour {

    @Rule
    public TemporaryFolder workDir = new TemporaryFolder();
    private Path root;

    @Before
    public void setUp() throws IOException {
        root = workDir.getRoot().toPath();
        write("a.tsv", "#col\tval\nx\ta\n");
        write("b.tsv", "#col\tval\ny\tb\n");
        write("c.tsv", "#col\tval\nz\tc\n");
        write("noheader.tsv", "x\ta\n");
        write("other.tsv", "#col\tother\nx\ta\n");
        write("t.nord", "a.tsv\tA\nb.tsv\tB\n");
        write("nested.nord", "t.nord\tT\nc.tsv\tC\n");
        write("self.nord", "self.nord\tS\na.tsv\tA\n");
        write("nolinefilter.nord", "## LINE_FILTER=false\na.tsv\tA\nb.tsv\tB\n");
        write("named.nord", "## SOURCE_COLUMN=PN\na.tsv\tA\nb.tsv\tB\n");
        write("mismatch.nord", "a.tsv\tA\nother.tsv\tO\n");
        write("headerless.nord", "noheader.tsv\tN\n");
        Files.createDirectories(root.resolve("folder.nord"));
        write("folder.nord/thedict.nord", "../a.tsv\tA\n../c.tsv\tC\n");
    }

    private void write(String name, String content) throws IOException {
        Files.writeString(root.resolve(name), content);
    }

    private String run(String query) {
        return TestUtils.runGorPipe(query, root.toString(), false);
    }

    private String error(String query) {
        try {
            return "no error: " + run(query);
        } catch (Exception e) {
            return e.getMessage().split("\n")[0];
        }
    }

    @Test
    public void plain() {
        Assert.assertEquals("ChromNOR\tPosNOR\tcol\tval\tSource\nchrN\t0\tx\ta\tA\nchrN\t0\ty\tb\tB\n", run("nor t.nord"));
    }

    @Test
    public void tagFilter() {
        Assert.assertEquals("ChromNOR\tPosNOR\tcol\tval\tSource\nchrN\t0\ty\tb\tB\n", run("nor -f B t.nord"));
    }

    @Test
    public void silentTagFilterNoMatch() {
        Assert.assertEquals("ChromNOR\tPosNOR\tcol\tval\tSource\n", run("nor -fs -f Z t.nord"));
    }

    @Test
    public void tagFilterNoMatch() {
        String e = error("nor -f Z t.nord");
        Assert.assertTrue(e, e.contains("Z"));
    }

    @Test
    public void sourceColumnOption() {
        Assert.assertEquals("ChromNOR\tPosNOR\tcol\tval\tX\nchrN\t0\tx\ta\tA\nchrN\t0\ty\tb\tB\n", run("nor -s X t.nord"));
    }

    @Test
    public void sourceColumnHeader() {
        Assert.assertEquals("ChromNOR\tPosNOR\tcol\tval\tPN\nchrN\t0\tx\ta\tA\nchrN\t0\ty\tb\tB\n", run("nor named.nord"));
    }

    @Test
    public void nested() {
        Assert.assertEquals("ChromNOR\tPosNOR\tcol\tval\tSource\nchrN\t0\tx\ta\tA\nchrN\t0\ty\tb\tB\nchrN\t0\tz\tc\tC\n",
                run("nor nested.nord"));
    }

    @Test
    public void recursion() {
        String e = error("nor self.nord");
        Assert.assertTrue(e, e.contains("Recursion detected"));
    }

    @Test
    public void lineFilterOff() {
        Assert.assertEquals("ChromNOR\tPosNOR\tcol\tval\nchrN\t0\tx\ta\nchrN\t0\ty\tb\n", run("nor nolinefilter.nord"));
    }

    @Test
    public void headerMismatch() {
        String e = error("nor mismatch.nord");
        Assert.assertTrue(e, e.contains("Headers do not match"));
    }

    @Test
    public void forceHeader() {
        // -h reads each entry's first line as its header, so it no longer matches the inferred dictionary header.
        Assert.assertTrue(run("nor headerless.nord").startsWith("ChromNOR\tPosNOR\t"));
        String e = error("nor -h headerless.nord");
        Assert.assertTrue(e, e.contains("Headers do not match"));
    }

    @Test
    public void folder() {
        // Nord folders are not read (not changed by ENGKNOW-4385).
        String e = error("nor folder.nord");
        Assert.assertTrue(e, e.contains("does not exist"));
    }

    @Test
    public void inCreate() {
        Assert.assertEquals(run("nor t.nord"), run("create #x# = nor t.nord; nor [#x#]"));
    }

    @Test
    public void serverMode() {
        Assert.assertEquals(run("nor t.nord"), TestUtils.runGorPipe("nor t.nord", root.toString(), true));
    }

    @Test
    public void linkToTargetNotNamedNord() throws IOException {
        // A .nord link may point to a file with any name (e.g. a versioned dict_v2.txt): the reader is chosen from
        // the name in the query, as before ENGKNOW-4385.  Broke with #190 ("No driver can read source").
        write("dict_v2.txt", "a.tsv\tA\nb.tsv\tB\n");
        write("odd.nord.link", root.resolve("dict_v2.txt") + "\n");
        write("ok.nord.link", root.resolve("t.nord") + "\n");
        String expected = run("nor t.nord");
        Assert.assertEquals(expected, run("nor ok.nord"));
        Assert.assertEquals(expected, run("nor ok.nord.link"));
        Assert.assertEquals(expected, run("nor odd.nord"));
        Assert.assertEquals(expected, run("nor odd.nord.link"));
        Assert.assertEquals(run("nor -f B t.nord"), run("nor -f B odd.nord"));
    }

    @Test
    public void readWithoutQueryOptions() {
        // ENGKNOW-4385: a .nord is read with the query's dictionary options (nor).  Opened through the driver
        // without them (e.g. gor x.nord) it is refused: before #190 the driver had no .nord reader and returned null.
        String e = error("gor t.nord");
        Assert.assertTrue(e, e.contains("A dictionary is read through a query, not on its own") && e.contains("t.nord"));
    }

    @Test
    public void driverReadWithoutSession() throws IOException {
        // The entries are read with the query session's file reader: a reference without a session is refused.
        var reference = new DictionarySourceReference(root.resolve("t.nord").toString(), null, root.toString(),
                Long.MAX_VALUE, null, null, null);
        try {
            GorDriverFactory.fromConfig().createIterator(reference);
            Assert.fail("expected an error");
        } catch (GorResourceException e) {
            Assert.assertTrue(e.getMessage(), e.getMessage().contains("A .nord dictionary is read in a query session"));
        }
    }

    @Test
    public void missingDictionary() {
        // Changed with ENGKNOW-4385: was "Input source contains no header", now the driver's check names the file.
        String e = error("nor missing.nord");
        Assert.assertTrue(e, e.contains("Input source does not exist") && e.contains("missing.nord"));
    }
}
