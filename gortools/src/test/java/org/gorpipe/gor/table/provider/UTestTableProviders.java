package org.gorpipe.gor.table.provider;

import org.gorpipe.exceptions.GorDataException;

import gorsat.TestUtils;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

/**
 * ENGKNOW-4385: provider registry and fallback.  The query must give the file-read result whenever the provider
 * fails or does not serve the table, and the provider must not be asked for in-memory tables.
 */
public class UTestTableProviders {

    @Rule
    public TemporaryFolder workDir = new TemporaryFolder();

    private Path gord;
    private Path nord;
    private TableReadProvider provider;

    @Before
    public void setUp() throws IOException {
        Path root = workDir.getRoot().toPath();
        Files.writeString(root.resolve("a.gor"), "Chrom\tPos\tval\nchr1\t1\ta\nchr1\t2\tb\n");
        Files.writeString(root.resolve("b.gor"), "Chrom\tPos\tval\nchr1\t3\tc\n");
        gord = root.resolve("t.gord");
        Files.writeString(gord, "a.gor\tA\nb.gor\tB\n");
        Files.writeString(root.resolve("a.tsv"), "#col\tval\nx\t1\n");
        Files.writeString(root.resolve("b.tsv"), "#col\tval\ny\t2\n");
        nord = root.resolve("t.nord");
        Files.writeString(nord, "a.tsv\tA\nb.tsv\tB\n");
        TableProviders.resetCounters();
    }

    @After
    public void tearDown() {
        if (provider != null) TableProviders.unregister(provider);
    }

    private String gorQuery() {
        return "gor " + gord + " -f B";
    }

    private String norQuery() {
        return "nor " + nord + " -f B";
    }

    @Test
    public void noProviderReadsFile() {
        String expected = "Chrom\tPos\tval\tSource\nchr1\t3\tc\tB\n";
        Assert.assertEquals(expected, TestUtils.runGorPipe(gorQuery()));
        Assert.assertEquals(0, TableProviders.getServedCount() + TableProviders.getErrorCount());
    }

    @Test
    public void providerThatThrowsFallsBackToFile() {
        String expected = TestUtils.runGorPipe(gorQuery());
        String expectedNor = TestUtils.runGorPipe(norQuery());
        provider = new Fixed(r -> { throw new IllegalStateException("service down"); });
        TableProviders.register(provider);
        Assert.assertEquals(expected, TestUtils.runGorPipe(gorQuery()));
        Assert.assertEquals(expectedNor, TestUtils.runGorPipe(norQuery()));
        Assert.assertEquals(2, TableProviders.getErrorCount());
        Assert.assertEquals(0, TableProviders.getServedCount());
    }

    @Test
    public void providerThatDoesNotServeFallsBackToFile() {
        String expected = TestUtils.runGorPipe(gorQuery());
        provider = new Fixed(r -> Optional.empty());
        TableProviders.register(provider);
        Assert.assertEquals(expected, TestUtils.runGorPipe(gorQuery()));
        Assert.assertEquals(1, TableProviders.getNotServedCount());
    }

    @Test
    public void disabledByProperty() {
        provider = new Fixed(r -> { throw new AssertionError("must not be called"); });
        TableProviders.register(provider);
        System.setProperty(TableProviders.ENABLED_PROPERTY, "false");
        try {
            TestUtils.runGorPipe(gorQuery());
            Assert.assertEquals(0, TableProviders.getErrorCount() + TableProviders.getServedCount());
        } finally {
            System.clearProperty(TableProviders.ENABLED_PROPERTY);
        }
    }

    @Test
    public void memPathsNotOffered() {
        Assert.assertTrue(TableProviders.isExcludedPath("mem:x.gord"));
        Assert.assertFalse(TableProviders.isExcludedPath("/x/y.gord"));
    }

    /**
     * Provider-served query must not open the table file: point the provider at a selection for a table file that
     * does not exist on disk.
     */
    @Test
    public void servedQueryDoesNotNeedTableFile() throws IOException {
        Path root = workDir.getRoot().toPath();
        String missing = root.resolve("served_only.gord").toString();
        provider = new Fixed(r -> Optional.of(new TableSelection("v1", root.toString(), java.util.Map.of(),
                new String[0], java.util.List.of(new SelectedSource("b.gor", "B", new String[]{"B"},
                null, SelectedSource.NO_POS, null, SelectedSource.NO_POS, false, null)), false, true, java.util.Set.of())));
        TableProviders.register(provider);
        Assert.assertEquals("Chrom\tPos\tval\tSource\nchr1\t3\tc\tB\n", TestUtils.runGorPipe("gor " + missing + " -f B"));
        Assert.assertEquals(1, TableProviders.getServedCount());
    }

    /** A provider serving a remote table must not make the query read local files (as for a remote .gord file). */
    @Test
    public void localEntryInRemoteServedTableIsRefused() {
        String local = workDir.getRoot().toPath().resolve("b.gor").toString();
        provider = new Fixed(r -> Optional.of(new TableSelection("v1", "s3://bucket/", java.util.Map.of(),
                new String[0], java.util.List.of(new SelectedSource(local, "B", new String[]{"B"},
                null, SelectedSource.NO_POS, null, SelectedSource.NO_POS, false, null)), false, true, java.util.Set.of())));
        TableProviders.register(provider);
        var e = Assert.assertThrows(Exception.class, () -> TestUtils.runGorPipe(gorQuery()));
        Assert.assertTrue(e.getMessage(), e.getMessage().contains("Local paths in remote dictionaries not allowed: " + local));
    }

    /**
     * Scope: in server mode a dictionary path outside the project is rejected by the query's file reader before any
     * provider is asked (a provider does not use the query's file reader to check access).
     */
    @Test
    public void outsideProjectPathInServerModeIsRejectedBeforeTheProvider() throws IOException {
        Path project = workDir.newFolder("project").toPath();
        java.util.List<String> offered = new java.util.ArrayList<>();
        provider = new Fixed(r -> {
            offered.add(r.path());
            return Optional.empty();
        });
        TableProviders.register(provider);
        var e = Assert.assertThrows(Exception.class,
                () -> TestUtils.runGorPipe("gor " + gord + " -f B", project.toString(), true, null));
        Assert.assertTrue(String.valueOf(e), offered.isEmpty());
    }

    /** A provider's user error (GorUserException) is the query's error: the file is not read. */
    @Test
    public void userErrorPassesThrough() {
        provider = new Fixed(r -> { throw new GorDataException("provider says: tag Z is not in the table"); });
        TableProviders.register(provider);
        var e = Assert.assertThrows(Exception.class, () -> TestUtils.runGorPipe("gor " + gord + " -f Z"));
        Assert.assertTrue(e.getMessage(), e.getMessage().contains("provider says: tag Z is not in the table"));
        Assert.assertEquals(1, TableProviders.getUserErrorCount());
        Assert.assertEquals(0, TableProviders.getErrorCount());
    }

    /** The partitions of a pgor share one provider selection (per-query cache). */
    @Test
    public void pgorAsksTheProviderOnce() {
        String expected = TestUtils.runGorPipe("pgor " + gord + " -f B");
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        TableClassesTableProvider tables = new TableClassesTableProvider();
        provider = new Fixed(r -> {
            calls.incrementAndGet();
            return tables.select(r);
        });
        TableProviders.register(provider);
        Assert.assertEquals(expected, TestUtils.runGorPipe("pgor " + gord + " -f B"));
        // One selection per query request plus the signature's version lookups, not one per partition (was 42).
        Assert.assertTrue("provider calls: " + calls.get(), calls.get() <= 3);
        Assert.assertTrue(TableProviders.getCacheHitCount() > 0);
    }

    /** A provider that fails before it is even asked (isEnabled throws) is skipped: queries read the file. */
    @Test
    public void brokenProviderIsSkipped() {
        String expected = TestUtils.runGorPipe(gorQuery());
        provider = new Fixed(r -> { throw new AssertionError("must not be asked"); }) {
            @Override
            public boolean isEnabled() {
                throw new IllegalStateException("broken");
            }
        };
        TableProviders.register(provider);
        Assert.assertEquals(expected, TestUtils.runGorPipe(gorQuery()));
    }

    /**
     * With a few tags the signature of a provider-served table includes the selected entry files, like the file
     * signature: an entry file rewritten in place (same table version) refreshes a cached result.
     */
    @Test
    public void signatureFollowsEntryFilesForFewTags() throws Exception {
        provider = new TableClassesTableProvider() {
            @Override
            public Optional<TableSelection> select(TableSelectRequest request) {
                // A constant version: only the entry files can change the signature.
                return super.select(request).map(s -> new TableSelection("constant", s.rootPath(), s.properties(),
                        s.columns(), s.sources(), s.hasDeletedEntries(), s.hasActiveTags(), s.allActiveTags()));
            }
        };
        TableProviders.register(provider);
        String query = "create #x# = gor " + gord + " -f B; gor [#x#]";
        Assert.assertEquals("Chrom\tPos\tval\tSource\nchr1\t3\tc\tB\n", TestUtils.runGorPipe(query));
        Thread.sleep(1100);
        Files.writeString(workDir.getRoot().toPath().resolve("b.gor"), "Chrom\tPos\tval\nchr1\t3\tchanged\n");
        Assert.assertEquals("Chrom\tPos\tval\tSource\nchr1\t3\tchanged\tB\n", TestUtils.runGorPipe(query));
    }

    /**
     * A provider that serves the test tables (from the table files) under a version the test sets, and counts its
     * selections.
     */
    private static class Versioned extends TableClassesTableProvider {
        final java.util.concurrent.atomic.AtomicReference<String> version = new java.util.concurrent.atomic.AtomicReference<>("v1");
        final java.util.concurrent.atomic.AtomicInteger selects = new java.util.concurrent.atomic.AtomicInteger();

        @Override
        public Optional<TableSelection> select(TableSelectRequest request) {
            selects.incrementAndGet();
            return super.select(request).map(s -> new TableSelection(version.get(), s.rootPath(), s.properties(),
                    s.columns(), s.sources(), s.hasDeletedEntries(), s.hasActiveTags(), s.allActiveTags()));
        }
    }

    private static String version(Optional<TableSelection> selection) {
        return selection.map(TableSelection::versionId).orElse(null);
    }

    /**
     * Review of #192, finding 1: a query signature that sees a new table version must not be followed by a read of
     * the selection cached for the same request id under the old version (the result cache would store old rows
     * under the new signature).  Signature with a few tags: it selects.
     */
    @Test
    public void signatureOfNewVersionDropsCachedSelectionFewTags() throws Exception {
        Versioned versioned = new Versioned();
        provider = versioned;
        TableProviders.register(provider);
        var reader = new org.gorpipe.gor.model.DriverBackedFileReader("", workDir.getRoot().toString());
        String path = gord.toString();
        java.util.Set<String> tags = java.util.Set.of("B");

        Assert.assertEquals("v1", version(TableProviders.select(path, reader, tags, true, false, "job-1")));
        versioned.version.set("v2");
        reader.getDictionarySignature(path, new String[]{"B"});
        Assert.assertEquals("v2", version(TableProviders.select(path, reader, tags, true, false, "job-1")));

        // Asked again once after the drop, then served from the cache.
        int selects = versioned.selects.get();
        Assert.assertEquals("v2", version(TableProviders.select(path, reader, tags, true, false, "job-1")));
        Assert.assertEquals(selects, versioned.selects.get());
    }

    /** As above, with the signature for all tags: it asks the provider for the version only. */
    @Test
    public void signatureOfNewVersionDropsCachedSelectionVersionOnly() throws Exception {
        java.util.concurrent.atomic.AtomicInteger versionAsks = new java.util.concurrent.atomic.AtomicInteger();
        Versioned versioned = new Versioned() {
            @Override
            public Optional<String> versionId(TableSelectRequest request) {
                versionAsks.incrementAndGet();
                return Optional.of(version.get());
            }
        };
        provider = versioned;
        TableProviders.register(provider);
        var reader = new org.gorpipe.gor.model.DriverBackedFileReader("", workDir.getRoot().toString());
        String path = gord.toString();

        Assert.assertEquals("v1", version(TableProviders.select(path, reader, null, true, false, "job-1")));
        versioned.version.set("v2");
        reader.getDictionarySignature(path, null);
        Assert.assertEquals(1, versionAsks.get());
        Assert.assertEquals("v2", version(TableProviders.select(path, reader, null, true, false, "job-1")));
    }

    /**
     * As above, through queries: the same create query run twice with one request id (a reused request id) around a
     * table change reads the new table.  The query's signature and its read must see the same table.
     */
    @Test
    public void reusedRequestIdAfterTableChangeReadsNewTable() throws Exception {
        Versioned versioned = new Versioned();
        provider = versioned;
        TableProviders.register(provider);
        Path root = workDir.getRoot().toPath();
        String cacheDir = workDir.newFolder("cache").toString();
        String[] args = {"create #x# = gor " + gord + " -f B; gor [#x#]", "-requestid", "job-1", "-cachedir", cacheDir,
                "-gorroot", root.toString()};

        Assert.assertEquals("Chrom\tPos\tval\tSource\nchr1\t3\tc\tB\n", TestUtils.runGorPipe(args, false));
        // The table changes: entry B is now another file, under a new version.
        Files.writeString(root.resolve("b2.gor"), "Chrom\tPos\tval\nchr1\t4\tnew\n");
        Files.writeString(gord, "a.gor\tA\nb2.gor\tB\n");
        versioned.version.set("v2");
        Assert.assertEquals("Chrom\tPos\tval\tSource\nchr1\t4\tnew\tB\n", TestUtils.runGorPipe(args, false));
    }

    /** A cached selection of the version the signature saw is kept. */
    @Test
    public void signatureOfSameVersionKeepsCachedSelection() throws Exception {
        Versioned versioned = new Versioned();
        provider = versioned;
        TableProviders.register(provider);
        var reader = new org.gorpipe.gor.model.DriverBackedFileReader("", workDir.getRoot().toString());
        String path = gord.toString();

        TableProviders.select(path, reader, null, true, false, "job-1");
        reader.getDictionarySignature(path, new String[]{"B"});
        int selects = versioned.selects.get();
        TableProviders.select(path, reader, null, true, false, "job-1");
        Assert.assertEquals(selects, versioned.selects.get());
    }

    /**
     * Review of #192, nit 3: a missing .gord that no provider serves is missing, as without providers (it was
     * reported as existing once any provider was registered).
     */
    @Test
    public void missingGordNotServedIsMissing() {
        String missing = workDir.getRoot().toPath().resolve("missing.gord").toString();
        String expected = errorMessage("gor " + missing);
        provider = new Fixed(r -> Optional.empty());
        TableProviders.register(provider);
        Assert.assertEquals(expected, errorMessage("gor " + missing));
    }

    /** A served-only table's user error is the query's error (not "does not exist"). */
    @Test
    public void servedOnlyGordUserError() {
        String missing = workDir.getRoot().toPath().resolve("served_only.gord").toString();
        provider = new Fixed(r -> { throw new GorDataException("provider says: no such tag"); });
        TableProviders.register(provider);
        String e = errorMessage("gor " + missing + " -f Z");
        Assert.assertTrue(e, e.contains("provider says: no such tag"));
    }

    /** Review of #192, nit 4: a .nord served by a provider is read without a table file, like a .gord. */
    @Test
    public void servedQueryDoesNotNeedNordFile() {
        Path root = workDir.getRoot().toPath();
        String missing = root.resolve("served_only.nord").toString();
        String expected = TestUtils.runGorPipe("nor " + nord + " -f B");
        provider = new Fixed(r -> Optional.of(new TableSelection("v1", root.toString(), java.util.Map.of(),
                new String[0], java.util.List.of(new SelectedSource("b.tsv", "B", new String[]{"B"},
                null, SelectedSource.NO_POS, null, SelectedSource.NO_POS, false, null)), false, true, java.util.Set.of())));
        TableProviders.register(provider);
        Assert.assertEquals(expected, TestUtils.runGorPipe("nor " + missing + " -f B"));
        Assert.assertEquals(1, TableProviders.getServedCount());
    }

    /**
     * Review of #192, nit 5: a .nord selection with nothing selected and no columns has no header to give: the table
     * file is read instead (its header comes from the first entry file).
     */
    @Test
    public void nordSelectionWithoutColumnsOrSourcesReadsFile() {
        String query = "nor -fs -f Z " + nord;
        String expected = TestUtils.runGorPipe(query);
        Assert.assertEquals("ChromNOR\tPosNOR\tcol\tval\tSource\n", expected);
        provider = new Fixed(r -> Optional.of(new TableSelection("v1", workDir.getRoot().toString(), java.util.Map.of(),
                new String[0], java.util.List.of(), false, true, java.util.Set.of())));
        TableProviders.register(provider);
        Assert.assertEquals(expected, TestUtils.runGorPipe(query));
    }

    private static String errorMessage(String query) {
        return Assert.assertThrows(Exception.class, () -> TestUtils.runGorPipe(query)).getMessage();
    }

    private interface Select {
        Optional<TableSelection> apply(TableSelectRequest r) throws Exception;
    }

    private static class Fixed implements TableReadProvider {
        private final Select select;

        Fixed(Select select) {
            this.select = select;
        }

        @Override
        public String getName() {
            return "fixed";
        }

        @Override
        public Optional<TableSelection> select(TableSelectRequest request) throws Exception {
            return select.apply(request);
        }
    }
}
