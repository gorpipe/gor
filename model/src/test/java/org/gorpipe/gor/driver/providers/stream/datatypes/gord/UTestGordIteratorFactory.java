package org.gorpipe.gor.driver.providers.stream.datatypes.gord;

import org.gorpipe.gor.driver.DataSource;
import org.gorpipe.gor.driver.GorDriverFactory;
import org.gorpipe.gor.driver.linkfile.LinkFile;
import org.gorpipe.exceptions.GorResourceException;
import org.gorpipe.gor.driver.meta.DictionarySourceReference;
import org.gorpipe.gor.driver.meta.SourceReference;
import org.gorpipe.gor.driver.meta.DictionaryOptions;
import org.gorpipe.gor.driver.providers.stream.datatypes.DictionaryReloadMetrics;
import org.gorpipe.gor.driver.providers.stream.sources.file.FileSource;
import org.gorpipe.gor.model.DriverBackedFileReader;
import org.gorpipe.gor.model.GenomicIterator;
import org.gorpipe.gor.session.GorSession;
import org.gorpipe.gor.session.ProjectContext;
import org.gorpipe.gor.session.SystemContext;
import org.gorpipe.gor.table.dictionary.gor.GorDictionaryTable;
import org.gorpipe.gor.table.util.PathUtils;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * ENGKNOW-4385: .gord is a data type of the driver framework.
 */
public class UTestGordIteratorFactory {

    @Rule
    public TemporaryFolder workDir = new TemporaryFolder();
    private Path root;

    @Before
    public void setUp() throws IOException {
        root = workDir.getRoot().toPath();
        Files.writeString(root.resolve("a.gor"), "Chrom\tPos\tval\nchr1\t1\ta\n");
        Files.writeString(root.resolve("b.gor"), "Chrom\tPos\tval\nchr1\t2\tb\n");
        Files.writeString(root.resolve("t.gord"), "## SOURCE_COLUMN=PN\na.gor\tA\nb.gor\tB\n");
    }

    @Test
    public void driverReadsDictionary() throws IOException {
        List<String> rows = new ArrayList<>();
        var reference = new DictionarySourceReference(root.resolve("t.gord").toString(), null, null, Long.MAX_VALUE,
                null, DictionaryOptions.DEFAULT, null);
        try (GenomicIterator it = GorDriverFactory.fromConfig().createIterator(reference)) {
            Assert.assertEquals("Chrom\tPos\tval\tPN", it.getHeader());
            while (it.hasNext()) rows.add(it.next().toString());
        }
        Assert.assertEquals(List.of("chr1\t1\ta\tA", "chr1\t2\tb\tB"), rows);
    }

    @Test
    public void dictionaryWithoutQueryIsRefused() {
        // FileReader.readHeaderLine falls back to the dictionary's raw first line, as before .gord had a factory.
        Assert.assertThrows(GorResourceException.class,
                () -> GorDriverFactory.fromConfig().createIterator(new SourceReference(root.resolve("t.gord").toString())));
    }

    /** A file source that, like object stores (S3, OCI), does not report folders as existing. */
    private static class FolderlessSource extends FileSource {
        FolderlessSource(SourceReference reference) {
            super(reference);
        }

        @Override
        public boolean exists() {
            return super.exists() && !Files.isDirectory(Path.of(getFullPath()));
        }
    }

    private static FolderlessSource folderless(Path path) {
        return new FolderlessSource(new DictionarySourceReference(path.toString(), null, null, Long.MAX_VALUE,
                null, DictionaryOptions.DEFAULT, null));
    }

    @Test
    public void dictionaryExistsAsFileOrFolder() throws IOException {
        Path folder = Files.createDirectories(root.resolve("folder.gord"));
        Files.writeString(folder.resolve("thedict.gord"), "../a.gor\tA\n");
        Path versioned = Files.createDirectories(root.resolve("versioned.gord").resolve("v1"));
        Files.writeString(versioned.resolve("thedict.gord"), "../../a.gor\tA\n");
        versioned = versioned.getParent();
        var reader = new DriverBackedFileReader("");
        LinkFile.createV1(new FileSource(versioned.resolve("thedict.gord.link").toString()), "")
                .appendEntry("v1/thedict.gord", "", null, reader)
                .save(reader);
        Path empty = Files.createDirectories(root.resolve("empty.gord"));

        GordIteratorFactory factory = new GordIteratorFactory();
        Assert.assertTrue("file", factory.exists(folderless(root.resolve("t.gord"))));
        Assert.assertTrue("folder", factory.exists(folderless(folder)));
        Assert.assertTrue("versioned folder", factory.exists(folderless(versioned)));
        Assert.assertFalse("folder without a dictionary", factory.exists(folderless(empty)));
        Assert.assertFalse("missing", factory.exists(folderless(root.resolve("missing.gord"))));
    }

    @Test
    public void folderIsProbedThroughTheQuerysFileReader() throws IOException {
        Path folder = Files.createDirectories(root.resolve("probed.gord"));
        Files.writeString(folder.resolve("thedict.gord"), "../a.gor\tA\n");
        withProbingSession(probed -> session -> {
            var source = new FolderlessSource(new DictionarySourceReference(folder.toString(), null, null, Long.MAX_VALUE,
                    null, DictionaryOptions.DEFAULT, session));
            Assert.assertTrue(new GordIteratorFactory().exists(source));
            Assert.assertTrue(probed.toString(), probed.stream().anyMatch(p -> p.endsWith("probed.gord/thedict.gord")));
        });
    }

    @Test
    public void linkedFolderIsProbedAtTheLinkTarget() throws IOException {
        // x.gord.link -> target.gord/ (a folder dictionary on a source without folders): the folder is the target.
        Path folder = Files.createDirectories(root.resolve("target.gord"));
        Files.writeString(folder.resolve("thedict.gord"), "../a.gor\tA\n");
        withProbingSession(probed -> session -> {
            var dictionary = new DictionarySourceReference(root.resolve("x.gord").toString(), null, null, Long.MAX_VALUE,
                    null, DictionaryOptions.DEFAULT, session);
            var target = new SourceReference(folder.toString(), dictionary);
            target.setCreatedFromLink(true);
            Assert.assertTrue(probed.toString(), new GordIteratorFactory().exists(new FolderlessSource(target)));
            Assert.assertTrue(probed.toString(), probed.stream().allMatch(p -> p.contains("target.gord/")));
        });
    }

    @Test
    public void localEntryInRemoteDictionaryIsRefused() throws IOException {
        // A remote dictionary must not read local files: an absolute local entry path is refused, as the legacy
        // Dictionary.resetFilePath did.  A local dictionary may list absolute local paths.
        String local = root.resolve("a.gor").toString();
        Path bucket = Files.createDirectories(root.resolve("bucket"));
        Files.writeString(bucket.resolve("abs.gord"), local + "\tA\n");
        String remoteRoot = "s3://bucket/";
        var reader = new DriverBackedFileReader("", root.toString()) {
            @Override
            public SourceReference createSourceReference(String url, boolean writeable) {
                // The bucket is served from a local folder.
                return super.createSourceReference(url.replace(remoteRoot, bucket + "/"), writeable);
            }
        };
        var session = new GorSession("remote");
        session.init(new ProjectContext.Builder().setFileReader(reader).build(), new SystemContext.Builder().build(), null);
        try {
            var remote = new DictionarySourceReference(remoteRoot + "abs.gord", null, null, Long.MAX_VALUE, null,
                    DictionaryOptions.DEFAULT, session);
            var e = Assert.assertThrows(GorResourceException.class, () -> GordReader.iterator(remote).close());
            Assert.assertTrue(e.getMessage(), e.getMessage().contains("Local paths in remote dictionaries not allowed: " + local));

            var localDictionary = new DictionarySourceReference(bucket.resolve("abs.gord").toString(), null, null,
                    Long.MAX_VALUE, null, DictionaryOptions.DEFAULT, session);
            try (GenomicIterator it = GordReader.iterator(localDictionary)) {
                Assert.assertTrue(it.hasNext());
                Assert.assertEquals("chr1\t1\ta\tA", it.next().toString());
            }
        } finally {
            session.close();
            GorSession.currentSession.remove();
        }
    }

    private interface ProbeTest {
        void run(GorSession session) throws IOException;
    }

    /** Runs {@code test} with a session whose file reader records the sources it resolves. */
    private void withProbingSession(java.util.function.Function<List<String>, ProbeTest> test) throws IOException {
        List<String> probed = new ArrayList<>();
        var reader = new DriverBackedFileReader("", root.toString()) {
            @Override
            public DataSource resolveDataSource(SourceReference reference) throws IOException {
                probed.add(reference.getUrl());
                return super.resolveDataSource(reference);
            }
        };
        var session = new GorSession("probe");
        session.init(new ProjectContext.Builder().setFileReader(reader).build(), new SystemContext.Builder().build(), null);
        try {
            test.apply(probed).run(session);
        } finally {
            session.close();
            GorSession.currentSession.remove();  // A session binds itself to the thread; close() does not unbind it.
        }
    }

    @Test
    public void driverReadsFolderDictionaryOnSourceWithoutFolders() throws IOException {
        Path folder = Files.createDirectories(root.resolve("folder.gord"));
        Files.writeString(folder.resolve("thedict.gord"), "## SOURCE_COLUMN=PN\n../a.gor\tA\n");
        List<String> rows = new ArrayList<>();
        try (GenomicIterator it = GorDriverFactory.fromConfig().createIterator(folderless(folder))) {
            while (it.hasNext()) rows.add(it.next().toString());
        }
        Assert.assertEquals(List.of("chr1\t1\ta\tA"), rows);
    }

    @Test
    public void driverRefusesMissingDictionary() {
        var e = Assert.assertThrows(GorResourceException.class,
                () -> GorDriverFactory.fromConfig().createIterator(folderless(root.resolve("missing.gord"))));
        Assert.assertTrue(e.getMessage(), e.getMessage().contains("Input source does not exist"));
    }

    @Test
    public void contentRootOfPlainDictionaryIsItsFolder() {
        GorDictionaryTable table = new GorDictionaryTable(root.resolve("t.gord").toString());
        Assert.assertEquals(table.getRootPath(), table.getContentRootPath());
    }

    @Test
    public void contentRootOfLinkedDictionaryIsTheLinkedFilesFolder() throws IOException {
        Path folder = root.resolve("sub.gord");
        Files.createDirectories(folder.resolve("v1"));
        Files.writeString(folder.resolve("v1").resolve("thedict.gord"), "../../a.gor\tA\n");
        var reader = new DriverBackedFileReader("");
        LinkFile.createV1(new FileSource(folder.resolve("thedict.gord.link").toString()), "")
                .appendEntry("v1/thedict.gord", "", null, reader)
                .save(reader);

        GorDictionaryTable table = new GorDictionaryTable(folder.toString());
        Assert.assertEquals(PathUtils.normalize(folder.resolve("v1").toString()),
                PathUtils.normalize(PathUtils.stripTrailingSlash(table.getContentRootPath())));
    }

    @Test
    public void reloadIsCountedOncePerDictionaryVersion() throws IOException {
        Path dict = root.resolve("reload.gord");
        Files.writeString(dict, "a.gor\tA\n");
        double before = DictionaryReloadMetrics.reloads("", DictionaryReloadMetrics.GORD);

        Assert.assertEquals(1, read(dict).size());
        Assert.assertEquals("first read loads the table", before + 1,
                DictionaryReloadMetrics.reloads("", DictionaryReloadMetrics.GORD), 0.0);

        Assert.assertEquals(1, read(dict).size());
        Assert.assertEquals("cached table is not loaded again", before + 1,
                DictionaryReloadMetrics.reloads("", DictionaryReloadMetrics.GORD), 0.0);

        Files.writeString(dict, "a.gor\tA\nb.gor\tB\n");
        Files.setLastModifiedTime(dict, FileTime.fromMillis(System.currentTimeMillis() + 10_000));
        Assert.assertEquals(2, read(dict).size());
        Assert.assertEquals("changed dictionary is loaded again", before + 2,
                DictionaryReloadMetrics.reloads("", DictionaryReloadMetrics.GORD), 0.0);
    }

    @Test
    public void loadAfterFailedFirstSelectionIsCounted() throws IOException {
        Path dict = root.resolve("failfirst.gord");
        Files.writeString(dict, "a.gor\tA\n");
        double before = DictionaryReloadMetrics.reloads("", DictionaryReloadMetrics.GORD);

        var unknownTag = new DictionaryOptions(Set.of("NOPE"), false, false, true, null, null, 0, Integer.MAX_VALUE,
                false, null, null, false);
        Assert.assertThrows(RuntimeException.class, () -> read(dict, unknownTag));
        Assert.assertEquals(1, read(dict, DictionaryOptions.DEFAULT).size());
        Assert.assertEquals("load after a failed selection is counted", before + 1,
                DictionaryReloadMetrics.reloads("", DictionaryReloadMetrics.GORD), 0.0);
    }

    @Test
    public void sharedTableIsCountedOnce() {
        // pgor partitions open the same cached table at once: one load, one count.
        Object table = new Object();
        Assert.assertTrue(DictionaryReloadMetrics.firstUse(table));
        Assert.assertFalse(DictionaryReloadMetrics.firstUse(table));
        Assert.assertTrue(DictionaryReloadMetrics.firstUse(new Object()));
    }

    private List<String> read(Path dict) throws IOException {
        return read(dict, DictionaryOptions.DEFAULT);
    }

    private List<String> read(Path dict, DictionaryOptions options) throws IOException {
        List<String> rows = new ArrayList<>();
        var reference = new DictionarySourceReference(dict.toString(), null, null, Long.MAX_VALUE,
                null, options, null);
        try (GenomicIterator it = GorDriverFactory.fromConfig().createIterator(reference)) {
            while (it.hasNext()) rows.add(it.next().toString());
        }
        return rows;
    }
}
