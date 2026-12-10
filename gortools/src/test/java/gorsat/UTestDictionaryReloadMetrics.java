package gorsat;

import org.gorpipe.gor.driver.providers.stream.datatypes.DictionaryReloadMetrics;
import org.gorpipe.gor.table.provider.ProviderMode;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;

/**
 * ENGKNOW-4386: dictionary reloads counted in the dictionary drivers, through real queries.
 */
public class UTestDictionaryReloadMetrics {

    @Rule
    public TemporaryFolder workDir = new TemporaryFolder();
    private Path root;

    @Before
    public void setUp() throws IOException {
        root = workDir.getRoot().toPath();
        Files.writeString(root.resolve("a.gor"), "Chrom\tPos\tval\nchr1\t1\ta\nchr2\t1\ta2\n");
        Files.writeString(root.resolve("b.gor"), "Chrom\tPos\tval\nchr1\t2\tb\n");
        // As on the servers: the query cache is a folder in the project (the default, java.io.tmpdir, holds the
        // test project itself).
        Files.createDirectories(root.resolve("result_cache"));
    }

    @Test
    public void pgorPartitionsShareOneGordLoad() throws IOException {
        Path dict = root.resolve("pgor_reload.gord");
        Files.writeString(dict, "a.gor\tA\nb.gor\tB\n");
        double before = gordReloads();

        // pgor runs one partition per chromosome, all on the one cached table: one load, not one per partition, and
        // the pgor result dictionary in result_cache is not counted.  The cache holds tables by soft reference, so
        // in a long test run a GC can drop the table and cause a genuine second load: allow that, not per-partition
        // counting.  (Exact counts: UTestGordIteratorFactory.reloadIsCountedOncePerDictionaryVersion.)
        Assert.assertEquals(3, count("pgor pgor_reload.gord"));
        double afterPgor = gordReloads();
        Assert.assertTrue("reloads " + (afterPgor - before), afterPgor - before >= 1 && afterPgor - before <= 2);

        Files.writeString(dict, "a.gor\tA\n");
        Files.setLastModifiedTime(dict, FileTime.fromMillis(System.currentTimeMillis() + 10_000));
        Assert.assertEquals(2, count("pgor pgor_reload.gord"));
        double afterChange = gordReloads();
        Assert.assertTrue("changed dictionary is loaded again: " + (afterChange - afterPgor),
                afterChange - afterPgor >= 1 && afterChange - afterPgor <= 2);
    }

    @Test
    public void everyNordReadIsAReload() throws IOException {
        Files.writeString(root.resolve("a.tsv"), "#Name\tValue\nx\t1\n");
        Files.writeString(root.resolve("b.tsv"), "#Name\tValue\ny\t2\n");
        Files.writeString(root.resolve("reload.nord"), "a.tsv\ta\nb.tsv\tb\n");
        double before = nordReloads();

        Assert.assertEquals(2, count("nor reload.nord"));
        Assert.assertEquals(before + 1, nordReloads(), 0.0);

        // A .nord table is not cached: the unchanged dictionary is read again.
        Assert.assertEquals(2, count("nor reload.nord"));
        Assert.assertEquals(before + 2, nordReloads(), 0.0);
    }

    @Test
    public void providerServedDictionariesAreNotReloads() throws IOException {
        Files.writeString(root.resolve("a.tsv"), "#Name\tValue\nx\t1\n");
        Files.writeString(root.resolve("served.nord"), "a.tsv\ta\n");
        Files.writeString(root.resolve("served.gord"), "a.gor\tA\nb.gor\tB\n");
        double gordBefore = gordReloads();
        double nordBefore = nordReloads();

        ProviderMode.enable(true);
        try {
            Assert.assertEquals(3, count("gor served.gord"));
            Assert.assertEquals(1, count("nor served.nord"));
        } finally {
            ProviderMode.disableAndCheck();
        }
        Assert.assertEquals(gordBefore, gordReloads(), 0.0);
        Assert.assertEquals(nordBefore, nordReloads(), 0.0);
    }

    @Test
    public void listFormNorIsNotAReload() throws IOException {
        // nor a.tsv b.tsv builds a table in memory: no .nord is read.
        Files.writeString(root.resolve("a.tsv"), "#Name\tValue\nx\t1\n");
        Files.writeString(root.resolve("b.tsv"), "#Name\tValue\ny\t2\n");
        double before = nordReloads();
        Assert.assertEquals(2, count("nor a.tsv b.tsv"));
        Assert.assertEquals(before, nordReloads(), 0.0);
    }

    @Test
    public void nordLoadWithFailedSelectionIsCounted() throws IOException {
        // The table is loaded, then the selection fails (unknown tag, no -fs): still a load.
        Files.writeString(root.resolve("a.tsv"), "#Name\tValue\nx\t1\n");
        Files.writeString(root.resolve("failsel.nord"), "a.tsv\ta\n");
        double before = nordReloads();
        Assert.assertThrows(Exception.class, () -> count("nor failsel.nord -f NOPE"));
        Assert.assertEquals(before + 1, nordReloads(), 0.0);
    }

    private int count(String query) {
        return TestUtils.runGorPipeCount(query, "-gorroot", root.toString(), "-cachedir", "result_cache");
    }

    private static double nordReloads() {
        return DictionaryReloadMetrics.reloads("project_10004", DictionaryReloadMetrics.NORD);
    }

    private static double gordReloads() {
        // TestSessionFactory sessions are in project_10004.
        return DictionaryReloadMetrics.reloads("project_10004", DictionaryReloadMetrics.GORD);
    }
}
