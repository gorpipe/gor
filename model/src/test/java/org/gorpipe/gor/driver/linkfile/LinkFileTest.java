package org.gorpipe.gor.driver.linkfile;

import org.gorpipe.exceptions.GorResourceException;
import org.gorpipe.gor.driver.GorDriverConfig;
import org.gorpipe.gor.driver.meta.SourceReference;
import org.gorpipe.gor.driver.providers.stream.sources.StreamSource;
import org.gorpipe.gor.driver.providers.stream.sources.file.FileSource;
import org.gorpipe.gor.model.DriverBackedFileReader;
import org.gorpipe.gor.model.FileReader;
import org.junit.*;
import org.junit.contrib.java.lang.system.EnvironmentVariables;
import org.junit.contrib.java.lang.system.RestoreSystemProperties;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.gorpipe.gor.driver.linkfile.LinkFile.*;
import static org.gorpipe.gor.driver.linkfile.LinkFileV1.LinkReuseStrategy.NO_REUSE;
import static org.gorpipe.gor.driver.linkfile.LinkFileV1.LinkReuseStrategy.REUSE;
import static org.gorpipe.gor.driver.linkfile.LinkFileV1.LinkReuseStrategy.REUSE_SILENT;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

public class LinkFileTest {

    @Rule
    public TemporaryFolder workDir = new TemporaryFolder();

    @Rule
    public final RestoreSystemProperties restoreSystemProperties = new RestoreSystemProperties();

    @Rule
    public final EnvironmentVariables environmentVariables
            = new EnvironmentVariables();

    private FileReader fileReader;

    private StreamSource mockSource;
    private StreamSource source;
    private final String v1LinkFileContent = """
            ## SERIAL = 2
            ## VERSION = 1
            #FILE\tTIMESTAMP\tMD5\tSERIAL\tINFO
            source/v1/ver1.gorz\t2024-12-15T11:21:30.790Z\tABCDEAF13422\t1\t
            source/v1/ver2.gorz\t2024-12-15T23:25:24.533Z\t334DEAF13422\t2\t
            """;
    // 2024-12-15T11:21:30.790Z  = 1734261690790
    // 2024-12-15T23:25:24.533Z  = 1734305124533L
    private final String v0LinkFileContent = "source/v0/verx.gorz\n";
    private final String simpleFile = "source/y.gorz";
    protected Path workPath;

    @Before
    public void setUp() throws IOException {
        workPath = workDir.getRoot().toPath().toAbsolutePath();

        source = new FileSource(workPath.resolve("test.link").toString());

        fileReader = new DriverBackedFileReader(null, workPath.toString());
        mockSource = mock(StreamSource.class);
    }

    @Test
    public void testCreateLinkFile() {
        LinkFile linkFile = LinkFile.create(source, v1LinkFileContent);
        assertNotNull(linkFile);
        assertTrue(linkFile instanceof LinkFileV1);
        assertEquals("1", linkFile.getMeta().getVersion());
        assertEquals(2, linkFile.getEntries().size());
        assertEquals(100, linkFile.getEntriesCountMax());
    }

    @Test
    public void testCreateLinkFileSimple() throws IOException {
        LinkFile linkFile = LinkFile.createV1(source, "test.gorz");
        assertNotNull(linkFile);
        assertTrue(linkFile instanceof LinkFileV1);
        assertEquals("1", linkFile.getMeta().getVersion());
        assertEquals(1, linkFile.getEntries().size());
        assertEquals(100, linkFile.getEntriesCountMax());
    }

    @Ignore("Fiddly test depending on system properties, ignore for now.  Can run in isolation to verify.")
    @Test
    public void testCreateLinkFileSimpleWithDefault0() {
        System.setProperty("gor.driver.link.default.version", "0");
        LinkFile linkFile = LinkFile.create(source, "test.gorz");
        assertNotNull(linkFile);
        assertTrue(linkFile instanceof LinkFileV0);
        assertEquals("0", linkFile.getMeta().getVersion());
        assertEquals(1, linkFile.getEntries().size());
        assertEquals(100, linkFile.getEntriesCountMax());
    }

    @Test
    public void testLoadLinkFile() throws IOException {
        Files.writeString(Path.of(source.getFullPath()), v1LinkFileContent);
        LinkFile linkFile = LinkFile.load(source);
        assertNotNull(linkFile);
        assertEquals(2, linkFile.getEntries().size());
        assertEquals(100, linkFile.getEntriesCountMax());
    }

    @Test
    public void testAppendEntry() {
        LinkFile linkFile = LinkFile.create(source, v1LinkFileContent);
        linkFile.appendEntry(simpleFile, "NEWMD5SUM", "Test1");
        assertEquals(3, linkFile.getEntries().size());
    }

    @Test
    public void testGetLatestPath() {
        when(mockSource.getFullPath()).thenReturn("/mnt/csa/projects/test/x.link");
        LinkFile linkFile = LinkFile.create(mockSource, v1LinkFileContent);
        assertEquals("/mnt/csa/projects/test/source/v1/ver2.gorz", linkFile.getLatestEntryUrl());
        linkFile.appendEntry(simpleFile, "NEWMD5SUM", "");
        assertEquals("/mnt/csa/projects/test/" + simpleFile, linkFile.getLatestEntryUrl());
    }

    @Test
    public void testGetTimedPath() {
        when(mockSource.getFullPath()).thenReturn("/mnt/csa/projects/test/x.link");
        LinkFile linkFile = LinkFile.create(mockSource, v1LinkFileContent);
        linkFile.appendEntry(simpleFile, "NEWMD5SUM");

        assertEquals(null, linkFile.getEntryUrl(1734261690790L - 1000));
        assertEquals("/mnt/csa/projects/test/source/v1/ver1.gorz", linkFile.getEntryUrl(1734261690790L + 1000));
        assertEquals("/mnt/csa/projects/test/source/v1/ver2.gorz", linkFile.getEntryUrl(1734305124533L));
        assertEquals("/mnt/csa/projects/test/source/v1/ver2.gorz", linkFile.getEntryUrl(1734305124533L + 1000));
        assertEquals("/mnt/csa/projects/test/" + simpleFile, linkFile.getEntryUrl(System.currentTimeMillis()));
    }

    @Test
    public void testSaveNewV1LinkFile() throws IOException {
        var linkPath = workPath.resolve("test.link");
        LinkFile linkFile = LinkFile.createV1(new FileSource(linkPath.toString()), "");
        linkFile.appendEntry(simpleFile, "NEWMD5SUM");
        linkFile.save(fileReader);
        String savedContent = Files.readString(linkPath);
        assertTrue(savedContent.contains("## VERSION = 1"));
        assertTrue(savedContent.contains(simpleFile));
    }

    @Test
    public void testSaveNewV0LinkFile() throws IOException {
        var linkPath = workPath.resolve("test.link");
        LinkFile linkFile = LinkFile.createV0(new FileSource(linkPath.toString()), "");
        linkFile.appendEntry(simpleFile, "NEWMD5SUM");
        linkFile.save(fileReader);
        String savedContent = Files.readString(linkPath);
        assertEquals(simpleFile, savedContent.trim());
    }

    @Test
    public void testSaveLinkFileV1ToV1() throws IOException {
        var linkPath = workPath.resolve("test.link");
        Files.writeString(linkPath, v1LinkFileContent);
        LinkFile linkFile = LinkFile.load(new FileSource(linkPath.toString()));
        linkFile.appendEntry(simpleFile, "NEWMD5SUM");
        linkFile.save(fileReader);
        String savedContent = Files.readString(linkPath);
        assertTrue(savedContent.startsWith("## SERIAL = 3"));
        assertTrue(savedContent.contains(simpleFile));
    }

    @Test
    public void testSaveLinkFileV0ToV0() throws IOException {
        var linkPath = workPath.resolve("test.link");
        Files.writeString(linkPath, "a/b/c.gorz");
        LinkFile linkFile = LinkFile.load(new FileSource(linkPath.toString()));
        linkFile.appendEntry(simpleFile, "NEWMD5SUM");
        linkFile.save(fileReader);
        String savedContent = Files.readString(linkPath);
        assertEquals(simpleFile, savedContent.trim());
    }

    @Test
    public void testSaveLinkFileV0ToV1() throws IOException {
        var linkPath = workPath.resolve("test.link");
        Files.writeString(linkPath, "a/b/c.gorz");
        LinkFile linkFile = LinkFile.loadV1(new FileSource(linkPath.toString()));
        linkFile.appendEntry(simpleFile, "NEWMD5SUM");
        linkFile.save(fileReader);
        String savedContent = Files.readString(linkPath);
        assertTrue(savedContent.contains("## VERSION = 1"));
        assertEquals(2, linkFile.getEntries().size());
        assertTrue(savedContent.contains(simpleFile));
    }

    @Test
    public void testSaveLinkFileV1ToV0() throws IOException {
        var linkPath = workPath.resolve("test.link");
        Files.writeString(linkPath, v1LinkFileContent);
        LinkFile linkFile = LinkFile.loadV0(new FileSource(linkPath.toString()));
        linkFile.appendEntry(simpleFile, "NEWMD5SUM");
        linkFile.save(fileReader);
        String savedContent = Files.readString(linkPath);
        assertEquals(simpleFile, savedContent.trim());
    }

    @Test(expected = GorResourceException.class)
    public void testInferDataFileNameFromLinkFile_Managed_TargetAlreadyExists_Throws() throws Exception {
        // When managed and the inferred target already exists, throw to prevent silent overwrite.
        // Mock the reader so exists() always returns true regardless of the (random) inferred path.
        String linkFileMeta = "## VERSION = 1\n## " + LinkFileMeta.HEADER_DATA_LIFECYCLE_MANAGED_KEY + " = true";
        FileReader mockReader = mock(FileReader.class);
        when(mockReader.exists(anyString())).thenReturn(true);

        LinkFileUtil.inferDataFileNameFromLinkFile(new FileSource("managed.gor.link"), linkFileMeta, mockReader);
    }

    @Test
    public void testInferDataFileNameFromLinkFile_Managed_TargetMissing_Succeeds() throws Exception {
        // When managed but the target does not yet exist, the call must succeed.
        String linkFileMeta = "## VERSION = 1\n## " + LinkFileMeta.HEADER_DATA_LIFECYCLE_MANAGED_KEY + " = true";
        FileReader mockReader = mock(FileReader.class);
        when(mockReader.exists(anyString())).thenReturn(false);

        String result = LinkFileUtil.inferDataFileNameFromLinkFile(new FileSource("managed2.gor.link"), linkFileMeta, mockReader);
        assertNotNull(result);
    }

    @Test
    public void testInferDataFileNameFromLinkFile_Unmanaged_TargetAlreadyExists_NoThrow() throws Exception {
        // When NOT managed, an existing target must not trigger an error.
        String linkFileMeta = "## VERSION = 1\n## " + LinkFileMeta.HEADER_DATA_LIFECYCLE_MANAGED_KEY + " = false";
        FileReader mockReader = mock(FileReader.class);
        when(mockReader.exists(anyString())).thenReturn(true);

        String result = LinkFileUtil.inferDataFileNameFromLinkFile(new FileSource("unmanaged.gor.link"), linkFileMeta, mockReader);
        assertNotNull(result);
    }

    @Test(expected = IllegalArgumentException.class)
    public void testInferDataFileNameFromLinkFile_NullOrEmptyPath() throws Exception {
        LinkFileUtil.inferDataFileNameFromLinkFile(new FileSource(""), null);
    }

    @Test
    public void testInferDataFileNameFromLinkFile_FromEnvVariable_WithProject() throws Exception {
        String root = "/managed/root";
        environmentVariables.set(GorDriverConfig.GOR_DRIVER_LINK_MANAGED_DATA_ROOT_URL, root);

        String result = LinkFileUtil.inferDataFileNameFromLinkFile(new FileSource(new SourceReference("x.gor.link", null, "/projects/test", -1, null,  null, false, false)), null);
        assertNotNull(result);
        assertTrue(result.matches((root + "/test/x/x_.*\\.gor").replace("/", "\\/")));
    }

    @Test
    public void testInferDataFileNameFromLinkFile_FromEnvVariable_WithOutProject() throws Exception {
        String root = "/managed/root";
        environmentVariables.set(GorDriverConfig.GOR_DRIVER_LINK_MANAGED_DATA_ROOT_URL, root);

        String result = LinkFileUtil.inferDataFileNameFromLinkFile(new FileSource("x.gor.link"), null);
        assertTrue(result.matches((root + "/x/x_.*\\.gor").replace("/", "\\/")));
    }

    @Test
    public void testInferDataFileNameFromLinkFile_FromExiting_File() throws Exception {
        String root = "/managed/fromfile";
        String linkFilePath =  "x.gor.link";
        Files.createDirectory(workPath.resolve("test"));
        Files.writeString(workPath.resolve("test").resolve(linkFilePath), root + "/source/y/y.gorz\n");

        String result = LinkFileUtil.inferDataFileNameFromLinkFile(new FileSource(new SourceReference(linkFilePath, null, workPath.resolve("test").toString(), -1, null,  null, false, false)), null);
        assertNotNull(result);
        assertTrue(result.matches((root + "/source/x/x_.*\\.gor").replace("/", "\\/")));
    }

    @Test
    public void testInferDataFileNameFromLinkFile_FromMetaParam() throws Exception {
        String root = "/managed/fromparam";
        String linkFilePath = "x.gor.link";
        String linkFileMeta = "## " + LinkFileMeta.HEADER_DATA_LOCATION_KEY + " = " + root;

        String result = LinkFileUtil.inferDataFileNameFromLinkFile(new FileSource(new SourceReference(linkFilePath)), linkFileMeta);
        assertNotNull(result);
        assertTrue(result.matches((root + "/x/x_..*\\.gor").replace("/", "\\/")));
    }

    @Test
    public void testInferDataFileNameFromLinkFile_FromMetaParam_ExistingFile() throws Exception {
        String fileroot = "/managed/fromfile";
        String linkFilePath = "x.gor.link";
        Files.writeString(workPath.resolve(linkFilePath), "## " + LinkFileMeta.HEADER_DATA_LOCATION_KEY + " = " + fileroot + "\nsource/y.gorz\n");

        String paramroot = "/managed/fromparam";
        String linkFileMeta = "## " + LinkFileMeta.HEADER_DATA_LOCATION_KEY + " = " + paramroot;

        String result = LinkFileUtil.inferDataFileNameFromLinkFile(new FileSource(new SourceReference(linkFilePath)), linkFileMeta);
        assertNotNull(result);
        assertTrue(result.matches((paramroot + "/x/x_.*\\.gor").replace("/", "\\/")));
    }

    @Test
    public void testInferDataFileNameFromLinkFile_AbsolutePath() throws Exception {
        String root = "/managed/root";
        environmentVariables.set(GorDriverConfig.GOR_DRIVER_LINK_MANAGED_DATA_ROOT_URL, root);

        String result = LinkFileUtil.inferDataFileNameFromLinkFile(new FileSource("/abs/path/x.gor.link"), null);

        assertNotNull(result);
        assertTrue(result.matches((root + "/x/x_.*\\.gor").replace("/", "\\/")));
    }

    @Test
    public void testLimitByNumberOfEntries() throws IOException {
        LinkFile linkFile = LinkFile.create(source, v1LinkFileContent);
        linkFile.setEntriesCountMax(2);
        linkFile.setEntriesCountMin(0);
        linkFile.setEntriesAgeMin(0);

        // Current entries: 2. Add one more.
        linkFile.appendEntry("new_entry.gor", "md5");
        linkFile.save(fileReader);

        LinkFile saved = LinkFile.loadV1(source);
        assertEquals(2, saved.getEntriesCount());
        // Verify the latest entry is the one we appended
        assertEquals(workPath.resolve("new_entry.gor").toString(), saved.getLatestEntryUrl());
        // Verify the oldest entry was dropped.
        assertEquals("source/v1/ver2.gorz", saved.getEntries().get(0).url());
    }

    @Test
    public void testLimitByTimestamp() throws IOException {
        // v1LinkFileContent contains timestamps:
        // ver1: 1734261690790
        // ver2: 1734305124533

        LinkFile linkFile = LinkFile.create(source, v1LinkFileContent);
        linkFile.setEntriesAgeMax(10000);
        linkFile.setEntriesCountMin(0);
        linkFile.setEntriesAgeMin(0);

        // Save with current time far in the future
        long futureTime = 1734305124533L + 20000;
        linkFile.save(futureTime, fileReader);

        LinkFile saved = LinkFile.loadV1(source);

        // Both original entries are older than 10s from futureTime; only the latest is kept.
        assertEquals(1, saved.getEntriesCount());
        assertEquals(linkFile.getLatestEntry().url(), saved.getLatestEntry().url());
    }

    @Test
    public void testLimitByMinCount() throws IOException {
        // Both original entries are older than EntriesAgeMax, but EntriesCountMin=1 protects the newest.
        LinkFile linkFile = LinkFile.create(source, v1LinkFileContent);
        linkFile.setEntriesAgeMax(10000);
        linkFile.setEntriesCountMin(1);
        linkFile.setEntriesAgeMin(0);

        long futureTime = 1734305124533L + 20000;
        linkFile.save(futureTime, fileReader);

        LinkFile saved = LinkFile.loadV1(source);
        assertEquals(1, saved.getEntriesCount());
        assertEquals(workPath.resolve("source/v1/ver2.gorz").toString(), saved.getLatestEntryUrl());
    }

    @Test
    public void testLimitByMinAge() throws IOException {
        // Both entries are just added with timestamp=now, so their age is ~0ms.
        // CountMax=1 would normally drop the older of the two, but MinAge=1h protects it.
        // Result: both entries are kept because the older one is too young to delete.
        long now = System.currentTimeMillis();
        String contentWithNowTimestamps = """
                ## SERIAL = 2
                ## VERSION = 1
                #FILE\tTIMESTAMP\tMD5\tSERIAL\tINFO
                source/v1/recent1.gorz\t%d\tAAA\t1\t
                source/v1/recent2.gorz\t%d\tBBB\t2\t
                """.formatted(now - 1000, now);

        LinkFile linkFile = LinkFile.create(source, contentWithNowTimestamps);
        linkFile.setEntriesCountMax(1);
        linkFile.setEntriesCountMin(0);
        linkFile.setEntriesAgeMin(60 * 60 * 1000L); // 1 hour — both entries are ~0-1s old, so both protected
        linkFile.save(now, fileReader);

        LinkFile saved = LinkFile.loadV1(source);
        assertEquals(2, saved.getEntriesCount());
    }

    @Test
    public void testLimitBySize() throws IOException {
        LinkFile linkFile = LinkFile.create(source, v1LinkFileContent);
        linkFile.getMeta().setProperty(LinkFileMeta.HEADER_REUSE_STRATEGY_KEY, NO_REUSE.name());

        // Generate a large info string to exceed default bytes.
        // 40% default chars * 3 entries should exceed it.
        String largeInfo = java.util.stream.IntStream.range(0, (int)(LINK_FILE_MAX_SIZE * 0.4)).mapToObj(i -> "x").reduce("", String::concat);

        linkFile.appendEntry("large1.gor", "md5", largeInfo);
        linkFile.appendEntry("large2.gor", "md5", largeInfo);
        linkFile.appendEntry("large3.gor", "md5", largeInfo);
        linkFile.save(fileReader);

        LinkFile saved = LinkFile.loadV1(source);

        // Should have fewer than 3+2=5 entries.
        // Likely latest 2 entries fit (~8kb + some), 3rd pushes over.
        assertTrue(saved.getEntriesCount() < 5);
        // Ensure latest is present
        assertEquals(workPath.resolve("large3.gor").toString(), saved.getLatestEntryUrl());
    }

    @Test
    public void testGarbageCollectionManaged() throws IOException {
        LinkFile linkFile = LinkFile.create(source, v1LinkFileContent);
        linkFile.setEntriesCountMax(1); // Force eviction of oldest
        linkFile.setEntriesCountMin(0);
        linkFile.setEntriesAgeMin(0);
        linkFile.getMeta().setProperty("DATA_LIFECYCLE_MANAGED", "true");

        FileReader mockReader = mock(FileReader.class);
        StreamSource mockDeletedSource = mock(StreamSource.class);

        // Original oldest is source/v1/ver1.gorz
        when(mockReader.resolveUrl(anyString())).thenReturn(mockDeletedSource);
        when(mockDeletedSource.exists()).thenReturn(true);

        linkFile.save(mockReader);

        // Verify async delete called. Use timeout because it's in a separate thread.
        verify(mockDeletedSource, timeout(1000).atLeastOnce()).delete();
        // Verify it tried to delete ver1 (the one evicted)
        verify(mockReader, timeout(1000)).resolveUrl(contains("ver1.gorz"));
    }

    @Test
    public void testNoGarbageCollectionUnmanaged() throws IOException {
        LinkFile linkFile = LinkFile.create(source, v1LinkFileContent);
        linkFile.setEntriesCountMax(1); // Force eviction
        linkFile.getMeta().setProperty("DATA_LIFECYCLE_MANAGED", "false");

        FileReader mockReader = mock(FileReader.class);
        StreamSource mockDeletedSource = mock(StreamSource.class);

        when(mockReader.resolveUrl(anyString())).thenReturn(mockDeletedSource);

        linkFile.save(mockReader);

        // Verify delete NOT called.
        verify(mockDeletedSource, after(500).never()).delete();
    }

    @Test
    public void testReuseStrategyReuseSkipsDuplicateLatestEntryUnManaged() throws IOException {
        var setupRes = setupReuseStrategyTest(REUSE, false, "source/v1/ver2.gorz");

        assertEquals(setupRes.initialCount, setupRes.linkFile.getEntriesCount());
        assertLatestSerialBumped(setupRes.latestBefore, setupRes.linkFile.getLatestEntry(), "new entry info");
        assertTrue(Files.exists(setupRes.newFile)); // Verify the new file is not used and not deleted.
    }

    @Test
    public void testReuseStrategyReuseNewUrlAddsEntryUnManaged() throws IOException {
        // Unmanaged: a new URL with the latest MD5 must not be dropped, the old URL may be deleted later.
        var setupRes = setupReuseStrategyTest(REUSE, false);

        assertEquals(setupRes.initialCount + 1, setupRes.linkFile.getEntriesCount());
        assertEquals(setupRes.newFile.toString(), setupRes.linkFile.getLatestEntry().url());
        assertTrue(Files.exists(setupRes.newFile));
    }

    @Test
    public void testReuseStrategyReuseDataCreatesNewEntryWithExistingUrlUnManaged() throws IOException {
        var setupRes = setupReuseStrategyTest(LinkFileV1.LinkReuseStrategy.REUSE_DATA, false, "source/v1/ver2.gorz");

        assertEquals(setupRes.initialCount + 1, setupRes.linkFile.getEntriesCount());
        var latestAfter = setupRes.linkFile.getLatestEntry();
        assertEquals("source/v1/ver2.gorz", latestAfter.url());
        assertEquals("new entry info", infoText(latestAfter));
        assertEquals(setupRes.latestBefore.serial() + 1, latestAfter.serial());
        assertTrue(Files.exists(setupRes.newFile)); // Verify the new file is not used and not deleted.
    }

    @Test
    public void testReuseStrategyReuseDataNewUrlKeepsNewUrlUnManaged() throws IOException {
        var setupRes = setupReuseStrategyTest(LinkFileV1.LinkReuseStrategy.REUSE_DATA, false);

        assertEquals(setupRes.initialCount + 1, setupRes.linkFile.getEntriesCount());
        assertEquals(setupRes.newFile.toString(), setupRes.linkFile.getLatestEntry().url());
    }

    @Test
    public void testReuseStrategyNoReuseKeepsNewUrlUnManaged() throws IOException {
        var setupRes = setupReuseStrategyTest(NO_REUSE, false);

        assertEquals(setupRes.initialCount + 1, setupRes.linkFile.getEntriesCount());
        var latestAfter = setupRes.linkFile.getLatestEntry();
        assertEquals(setupRes.newFile.toString(), latestAfter.url());
        assertEquals("new entry info", infoText(latestAfter));
        assertTrue(Files.exists(setupRes.newFile)); // Verify the new file is not used and not deleted.
    }

    @Test
    public void testReuseStrategyReuseSkipsDuplicateLatestEntryManaged() throws IOException {
        var setupRes = setupReuseStrategyTest(REUSE, true);

        assertEquals(setupRes.initialCount, setupRes.linkFile.getEntriesCount());
        assertLatestSerialBumped(setupRes.latestBefore, setupRes.linkFile.getLatestEntry(), "new entry info");
        assertFalse(Files.exists(setupRes.newFile)); // Verify the new file is not used and deleted.
    }

    @Test
    public void testReuseStrategyReuseDataCreatesNewEntryWithExistingUrlManaged() throws IOException {
        var setupRes = setupReuseStrategyTest(LinkFileV1.LinkReuseStrategy.REUSE_DATA, true);

        assertEquals(setupRes.initialCount + 1, setupRes.linkFile.getEntriesCount());
        var latestAfter = setupRes.linkFile.getLatestEntry();
        assertEquals("source/v1/ver2.gorz", latestAfter.url());
        assertEquals("new entry info", infoText(latestAfter));
        assertEquals(setupRes.latestBefore.serial() + 1, latestAfter.serial());
        assertFalse(Files.exists(setupRes.newFile)); // Verify the new file is not used and deleted.
    }

    @Test
    public void testReuseStrategyNoReuseKeepsNewUrlManaged() throws IOException {
        var setupRes = setupReuseStrategyTest(NO_REUSE, true);

        assertEquals(setupRes.initialCount + 1, setupRes.linkFile.getEntriesCount());
        var latestAfter = setupRes.linkFile.getLatestEntry();
        assertEquals(setupRes.newFile.toString(), latestAfter.url());
        assertEquals("new entry info", infoText(latestAfter));
        assertTrue(Files.exists(setupRes.newFile)); // Verify the new file is not used and not deleted.
    }

    @Test
    public void testReuseStrategyReuseKeepsNewUrlUnManagedDontDeleteExisting() throws IOException {
        LinkFile linkFile = LinkFile.create(source, v1LinkFileContent);
        linkFile.getMeta().setProperty(LinkFileMeta.HEADER_REUSE_STRATEGY_KEY, REUSE.name());
        linkFile.getMeta().setProperty(LinkFileMeta.HEADER_DATA_LIFECYCLE_MANAGED_KEY, String.valueOf(true));

        int initialCount = linkFile.getEntriesCount();
        var latestBefore = linkFile.getLatestEntry();

        Path newFile = workPath.resolve("ver3.gor");
        Files.writeString(newFile, "#Chrom\tPos\nchr1\t100\n");
        // Add same entry twice, make sure we dont delete the file.
        linkFile.appendEntry(newFile.toString(), "123", "new entry info", fileReader);
        linkFile.appendEntry(newFile.toString(), "123", "new entry info", fileReader);

        assertEquals(initialCount + 1, linkFile.getEntriesCount());
        assertNotEquals(latestBefore, linkFile.getLatestEntry());
        assertEquals("new entry info", infoText(linkFile.getLatestEntry()));
        assertTrue(Files.exists(newFile)); // Verify the new file is not used and deleted.
    }

    @Test
    public void testManagedReuseSameDataAbsoluteUrlKeepsData() throws IOException {
        // The latest entry is relative, the update gives the same file as an absolute path: it is the data the link
        // serves and must not be deleted.
        Path data = workPath.resolve("source/v1/ver2.gorz");
        Files.createDirectories(data.getParent());
        Files.writeString(data, "#Chrom\tPos\nchr1\t100\n");
        LinkFile linkFile = LinkFile.create(source, v1LinkFileContent);
        linkFile.getMeta().setProperty(LinkFileMeta.HEADER_DATA_LIFECYCLE_MANAGED_KEY, "true");
        var latestBefore = linkFile.getLatestEntry();

        linkFile.appendEntry(data.toString(), "334DEAF13422", "new entry info", fileReader);

        assertTrue(Files.exists(data));
        assertLatestSerialBumped(latestBefore, linkFile.getLatestEntry(), "new entry info");
        assertEquals(new AppendResult(true, null, null), linkFile.getLastAppend());
    }

    @Test
    public void testManagedReuseReportsDeletedData() throws IOException {
        var setupRes = setupReuseStrategyTest(REUSE, true);

        assertFalse(Files.exists(setupRes.newFile));
        assertEquals(new AppendResult(true, workPath.resolve("source/v1/ver2.gorz").toString(),
                setupRes.newFile.toString()), setupRes.linkFile.getLastAppend());
    }

    @Test
    public void testManagedReuseMissingDataNotReportedDeleted() throws IOException {
        LinkFile linkFile = LinkFile.create(source, v1LinkFileContent);
        linkFile.getMeta().setProperty(LinkFileMeta.HEADER_DATA_LIFECYCLE_MANAGED_KEY, "true");

        linkFile.appendEntry(workPath.resolve("missing.gorz").toString(), "334DEAF13422", "", fileReader);

        assertTrue(linkFile.getLastAppend().dataReused());
        assertNull(linkFile.getLastAppend().deletedUrl());
    }

    @Test
    public void testManagedReuseDeletesDataFileNotLinkSubPath() throws IOException {
        // A link read with a sub-path (link to a folder) must delete the data file given, not <file><subpath>.
        var subPathSource = new FileSource(new SourceReference(workPath.resolve("test.link").toString(), null,
                workPath.toString(), -1, null, "/sub/x.gor", false, false));
        LinkFile linkFile = LinkFile.create(subPathSource, v1LinkFileContent);
        linkFile.getMeta().setProperty(LinkFileMeta.HEADER_DATA_LIFECYCLE_MANAGED_KEY, "true");
        Path newFile = workPath.resolve("ver3.gor");
        Files.writeString(newFile, "#Chrom\tPos\nchr1\t100\n");

        linkFile.appendEntry(newFile.toString(), "334DEAF13422", "", fileReader);

        assertFalse(Files.exists(newFile));
        assertEquals(newFile.toString(), linkFile.getLastAppend().deletedUrl());
    }

    @Test
    public void testAppendNewDataReportsNoReuse() throws IOException {
        LinkFile linkFile = LinkFile.create(source, v1LinkFileContent);
        linkFile.appendEntry("source/v1/ver3.gorz", "NEWMD5", "", fileReader);

        assertEquals(AppendResult.NEW_DATA, linkFile.getLastAppend());
    }

    @Test
    public void testManagedDuplicateUrlComparedResolved() {
        // Absolute path of an existing relative entry with other data would overwrite that entry's data.
        LinkFile linkFile = LinkFile.create(source, v1LinkFileContent);
        linkFile.getMeta().setProperty(LinkFileMeta.HEADER_DATA_LIFECYCLE_MANAGED_KEY, "true");

        var url = workPath.resolve("source/v1/ver1.gorz").toString();
        assertThrows(IllegalArgumentException.class, () -> linkFile.appendEntry(url, "OTHERMD5", "", fileReader));
    }

    @Test
    public void testGarbageCollectionKeepsDataOfNewerEntryWithOtherUrlForm() throws IOException {
        // The evicted entry is relative, the newer entry points at the same file with an absolute path.
        var content = """
                ## SERIAL = 2
                ## VERSION = 1
                #FILE\tTIMESTAMP\tMD5\tSERIAL\tINFO
                source/v1/ver2.gorz\t2024-12-15T11:21:30.790Z\t334DEAF13422\t1\t
                %s\t2024-12-15T23:25:24.533Z\t334DEAF13422\t2\t
                """.formatted(workPath.resolve("source/v1/ver2.gorz"));
        LinkFile linkFile = LinkFile.create(source, content);
        linkFile.setEntriesCountMax(1);
        linkFile.setEntriesCountMin(0);
        linkFile.setEntriesAgeMin(0);
        linkFile.getMeta().setProperty("DATA_LIFECYCLE_MANAGED", "true");
        FileReader mockReader = mock(FileReader.class);

        linkFile.save(mockReader);

        assertEquals(1, LinkFile.loadV1(source).getEntriesCount());
        verify(mockReader, after(500).never()).resolveUrl(anyString());
    }

    // --- MD5 fix: null/empty MD5 handling ---

    @Test
    public void testReuseStrategy_emptyMd5_doesNotMatchAnotherEmptyMd5() throws IOException {
        // Two entries with empty MD5 must NOT be treated as duplicates via MD5 match.
        // With REUSE strategy they should not collapse into one entry just because both have no MD5.
        LinkFile linkFile = LinkFile.create(source, v1LinkFileContent);
        linkFile.getMeta().setProperty(LinkFileMeta.HEADER_REUSE_STRATEGY_KEY, REUSE.name());
        linkFile.getMeta().setProperty(LinkFileMeta.HEADER_DATA_LIFECYCLE_MANAGED_KEY, "false");

        int initialCount = linkFile.getEntriesCount();

        // Append two entries with no MD5 and distinct URLs — each should create a separate entry.
        linkFile.appendEntry("no_md5_file1.gor", "", "first entry", fileReader);
        linkFile.appendEntry("no_md5_file2.gor", "", "second entry", fileReader);

        assertEquals(initialCount + 2, linkFile.getEntriesCount());
    }

    @Test
    public void testReuseStrategy_emptyMd5_usesTimestampFallback() throws IOException {
        // With empty MD5, canReuseEntryWithSameUrl should fall through to timestamp comparison
        // rather than incorrectly matching two entries just because both have no MD5.
        System.setProperty("gor.link.versioned.allow.overwrite", "false");
        try {
            LinkFile linkFile = LinkFile.createV1(source, "");
            Path file1 = workPath.resolve("shared_url.gor");
            Files.writeString(file1, "#Chrom\tPos\nchr1\t100\n");

            // First append with empty MD5 — establishes the URL.
            linkFile.appendEntry(file1.toString(), "", "first", fileReader);

            // Second append with the same URL and same (empty) MD5 — the fallback is to compare
            // timestamps. Since ver1 timestamp <= file's last-modified, it should succeed.
            linkFile.appendEntry(file1.toString(), "", "second", fileReader);

            // If we reach here without an exception the timestamp fallback was used (not a false MD5 match).
            assertEquals(2, linkFile.getEntriesCount());
        } finally {
            System.clearProperty("gor.link.versioned.allow.overwrite");
        }
    }

    // --- checkIntegrity() ---

    @Test
    public void testCheckIntegrity_cleanFile_noViolations() {
        LinkFile linkFile = LinkFile.create(source, v1LinkFileContent);
        var violations = linkFile.checkIntegrity();
        assertTrue("Expected no violations for a well-formed link file", violations.isEmpty());
    }

    @Test
    public void testCheckIntegrity_serialNotMonotonicAfterTimestampSort() {
        // Entries are stored with ascending timestamps but descending serials.
        // After parsing (which sorts by timestamp) the serial order is violated.
        String corruptContent = """
                ## SERIAL = 2
                ## VERSION = 1
                #FILE\tTIMESTAMP\tMD5\tSERIAL\tINFO
                a.gorz\t2024-12-15T23:25:24.533Z\tAAA\t1\t
                b.gorz\t2024-12-15T11:21:30.790Z\tBBB\t2\t
                """;
        LinkFile linkFile = LinkFile.create(source, corruptContent);
        var violations = linkFile.checkIntegrity();
        assertFalse("Expected a serial-order violation", violations.isEmpty());
        assertTrue(violations.stream().anyMatch(v -> v.contains("serial")));
    }

    @Test
    public void testCheckIntegrity_duplicateSerials() {
        String corruptContent = """
                ## SERIAL = 2
                ## VERSION = 1
                #FILE\tTIMESTAMP\tMD5\tSERIAL\tINFO
                a.gorz\t2024-12-15T11:21:30.790Z\tAAA\t2\t
                b.gorz\t2024-12-15T23:25:24.533Z\tBBB\t2\t
                """;
        LinkFile linkFile = LinkFile.create(source, corruptContent);
        var violations = linkFile.checkIntegrity();
        assertFalse("Expected a serial-order violation", violations.isEmpty());
        assertTrue(violations.stream().anyMatch(v -> v.contains("serial")));
    }

    @Test
    public void testCheckIntegrity_urlReusedWithDifferentMd5() {
        // The same URL appearing with two different non-empty MD5s means the file was overwritten.
        String content = """
                ## SERIAL = 2
                ## VERSION = 1
                #FILE\tTIMESTAMP\tMD5\tSERIAL\tINFO
                shared.gorz\t2024-12-15T11:21:30.790Z\tAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA\t1\t
                shared.gorz\t2024-12-15T23:25:24.533Z\tBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB\t2\t
                """;
        LinkFile linkFile = LinkFile.create(source, content);
        var violations = linkFile.checkIntegrity();
        assertFalse("Expected a URL-reuse-with-different-MD5 violation", violations.isEmpty());
        assertTrue(violations.stream().anyMatch(v -> v.contains("shared.gorz")));
    }

    @Test
    public void testCheckIntegrity_urlReusedWithSameMd5_noViolation() {
        // The same URL with the same MD5 is fine (same content, URL just repeated in history).
        String content = """
                ## SERIAL = 2
                ## VERSION = 1
                #FILE\tTIMESTAMP\tMD5\tSERIAL\tINFO
                shared.gorz\t2024-12-15T11:21:30.790Z\tAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA\t1\t
                shared.gorz\t2024-12-15T23:25:24.533Z\tAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA\t2\t
                """;
        LinkFile linkFile = LinkFile.create(source, content);
        var violations = linkFile.checkIntegrity();
        assertTrue("Same URL with same MD5 should not be a violation", violations.isEmpty());
    }

    @Test
    public void testCheckIntegrity_v0_alwaysClean() {
        LinkFile v0 = LinkFile.createV0(source, "some/path.gorz");
        assertTrue(v0.checkIntegrity().isEmpty());
    }

    // --- validate() ---

    // Corrupt V1 content: entries have ascending timestamps but descending serials,
    // so after parsing (which sorts by timestamp) the serial order is violated.
    private static final String CORRUPT_V1_CONTENT = """
            ## SERIAL = 2
            ## VERSION = 1
            #FILE\tTIMESTAMP\tMD5\tSERIAL\tINFO
            a.gorz\t2024-12-15T23:25:24.533Z\tAAA\t1\t
            b.gorz\t2024-12-15T11:21:30.790Z\tBBB\t2\t
            """;

    @Test
    public void testValidate_false_cleanFile_doesNotThrow() {
        System.setProperty(LINK_FILE_VALIDATE_LOAD, "false");
        System.setProperty(LINK_FILE_VALIDATE_SAVE, "false");
        LinkFile linkFile = LinkFile.create(source, v1LinkFileContent);
        assertNotNull(linkFile);
        linkFile.save(fileReader);
    }

    @Test
    public void testValidate_false_corruptFile_doesNotThrow() {
        System.setProperty(LINK_FILE_VALIDATE_LOAD, "false");
        System.setProperty(LINK_FILE_VALIDATE_SAVE, "false");
        LinkFile linkFile = LinkFile.create(source, CORRUPT_V1_CONTENT);
        assertNotNull(linkFile);
        linkFile.save(fileReader);
    }

    @Test
    public void testValidate_true_calledOnConstruction_cleanFile() {
        System.setProperty(LINK_FILE_VALIDATE_LOAD, "true");
        LinkFile.create(source, v1LinkFileContent);
    }

    @Test(expected = GorResourceException.class)
    public void testValidate_true_calledOnConstruction_corruptFile() {
        System.setProperty(LINK_FILE_VALIDATE_LOAD, "true");
        LinkFile.create(source, CORRUPT_V1_CONTENT);
    }

    @Test
    public void testValidate_calledOnSave_cleanFile() {
        System.setProperty(LINK_FILE_VALIDATE_LOAD, "false");
        System.setProperty(LINK_FILE_VALIDATE_SAVE, "true");
        LinkFile linkFile = LinkFile.create(source, v1LinkFileContent);
        linkFile.save(fileReader);
    }

    @Test(expected = GorResourceException.class)
    public void testValidate_calledOnSave_corruptFile() {
        System.setProperty(LINK_FILE_VALIDATE_LOAD, "false");
        System.setProperty(LINK_FILE_VALIDATE_SAVE, "true");
        LinkFile linkFile = LinkFile.create(source, CORRUPT_V1_CONTENT);
        linkFile.save(fileReader);
    }

    @Test
    public void testValidate_v0_doesNotThrow() {
        // V0 has no invariants; validate() must always succeed silently.
        LinkFile v0 = LinkFile.createV0(source, "some/path.gorz");
        v0.validate(); // must not throw
    }

    record ReuseStrategySetupResult(LinkFile linkFile, int initialCount, LinkFileEntry latestBefore, Path newFile) {}
    // --- ENGKNOW-4417: REUSE default, REUSE_SILENT ---

    @Test
    public void testDefaultReuseStrategyIsReuse() {
        assertEquals(REUSE, LinkFileV1.defaultReuseStrategy);

        LinkFile linkFile = LinkFile.create(source, v1LinkFileContent);  // No REUSE_STRATEGY header.
        var latestBefore = linkFile.getLatestEntry();

        linkFile.appendEntry(latestBefore.url(), latestBefore.md5(), "", fileReader);

        assertEquals(2, linkFile.getEntriesCount());
        assertLatestSerialBumped(latestBefore, linkFile.getLatestEntry(), infoText(latestBefore));
    }

    @Test
    public void testReuseRepeatedSameMd5KeepsBumpingLatest() {
        // A, B, A (reuses A's data as a new entry), A, A: the last two only bump the latest serial,
        // even though an older entry (the first A) also carries the MD5.
        LinkFile linkFile = LinkFile.create(source, v1LinkFileContent);
        var md5A = linkFile.getEntries().get(0).md5();

        linkFile.appendEntry("source/v1/ver1.gorz", md5A, "A again", fileReader);
        assertEquals(3, linkFile.getEntriesCount());
        var latestBefore = linkFile.getLatestEntry();
        assertEquals("source/v1/ver1.gorz", latestBefore.url());

        linkFile.appendEntry("source/v1/ver1.gorz", md5A, "A once more", fileReader);
        linkFile.appendEntry("source/v1/ver1.gorz", md5A, "", fileReader);

        assertEquals(3, linkFile.getEntriesCount());
        var latestAfter = linkFile.getLatestEntry();
        assertEquals(latestBefore.url(), latestAfter.url());
        assertEquals(latestBefore.timestamp(), latestAfter.timestamp());
        assertEquals("A once more", infoText(latestAfter));  // Latest non-empty INFO kept.
        assertEquals(latestBefore.serial() + 2, latestAfter.serial());
        assertEquals(Integer.toString(latestBefore.serial()), originalSerial(latestAfter));
        assertEquals("2", LinkFileEntryInfo.parse(latestAfter.info()).get(LinkFileEntryInfo.KEY_IDENTICAL_UPDATES));
        assertTrue(linkFile.checkIntegrity().isEmpty());
    }

    @Test
    public void testReuseNoOpIsSavedWithSerialBump() throws IOException {
        LinkFile.create(source, v1LinkFileContent).save(fileReader);
        var linkFile = LinkFile.load(source);
        var latestBefore = linkFile.getLatestEntry();

        linkFile.appendEntry(latestBefore.url(), latestBefore.md5(), "same data", fileReader);
        linkFile.save(fileReader);

        var saved = LinkFile.load(source);
        assertEquals(2, saved.getEntriesCount());
        assertEquals(linkFile.getSerial(), saved.getSerial());
        // The first save raised the file serial to 3 (above the latest entry, 2), so the update gets 4.
        assertLatestSerialBumped(latestBefore, saved.getLatestEntry(), "same data", 4);
    }

    @Test
    public void testReuseSilentSkipsDuplicateLatestEntryUnManaged() throws IOException {
        var setupRes = setupReuseStrategyTest(REUSE_SILENT, false, "source/v1/ver2.gorz");

        assertEquals(setupRes.initialCount, setupRes.linkFile.getEntriesCount());
        assertEquals(setupRes.latestBefore, setupRes.linkFile.getLatestEntry());
        assertTrue(Files.exists(setupRes.newFile));
    }

    @Test
    public void testReuseSilentSkipsDuplicateLatestEntryManaged() throws IOException {
        var setupRes = setupReuseStrategyTest(REUSE_SILENT, true);

        assertEquals(setupRes.initialCount, setupRes.linkFile.getEntriesCount());
        assertEquals(setupRes.latestBefore, setupRes.linkFile.getLatestEntry());
        assertFalse(Files.exists(setupRes.newFile)); // Not used and managed, so deleted.
    }

    @Test
    public void testReuseSilentDoesNotRewriteFile() throws IOException {
        var linkPath = Path.of(source.getFullPath());
        var created = LinkFile.create(source, v1LinkFileContent);
        created.getMeta().setProperty(LinkFileMeta.HEADER_REUSE_STRATEGY_KEY, REUSE_SILENT.name());
        created.save(fileReader);
        var contentBefore = Files.readString(linkPath);

        var linkFile = LinkFile.load(source);
        linkFile.appendEntry("source/v1/ver2.gorz", linkFile.getLatestEntry().md5(), "same data", fileReader);
        linkFile.save(fileReader);

        assertEquals(contentBefore, Files.readString(linkPath));
    }

    @Test
    public void testReuseSilentSavesWhenHeaderChanged() throws IOException {
        var created = LinkFile.create(source, v1LinkFileContent);
        created.getMeta().setProperty(LinkFileMeta.HEADER_REUSE_STRATEGY_KEY, REUSE_SILENT.name());
        created.save(fileReader);

        var linkFile = LinkFile.load(source);
        linkFile.getMeta().setProperty(LinkFileMeta.HEADER_ENTRIES_COUNT_MAX_KEY, "7");
        linkFile.appendEntry("source/v1/ver2.gorz", linkFile.getLatestEntry().md5(), "same data", fileReader);
        linkFile.save(fileReader);

        var saved = LinkFile.load(source);
        assertEquals(7, saved.getEntriesCountMax());
        assertEquals(2, saved.getEntriesCount());
    }

    @Test
    public void testReuseSilentSavesWhenEntryAdded() throws IOException {
        var created = LinkFile.create(source, v1LinkFileContent);
        created.getMeta().setProperty(LinkFileMeta.HEADER_REUSE_STRATEGY_KEY, REUSE_SILENT.name());
        created.save(fileReader);

        var linkFile = LinkFile.load(source);
        linkFile.appendEntry("source/v1/ver2.gorz", linkFile.getLatestEntry().md5(), "same data", fileReader);
        linkFile.appendEntry("source/v1/ver3.gorz", "NEWMD5", "new data", fileReader);
        linkFile.save(fileReader);

        var saved = LinkFile.load(source);
        assertEquals(3, saved.getEntriesCount());
        assertEquals("NEWMD5", saved.getLatestEntry().md5());
    }

    @Test
    public void testReuseSilentSavesAfterRollback() throws IOException {
        var created = LinkFile.create(source, v1LinkFileContent);
        created.getMeta().setProperty(LinkFileMeta.HEADER_REUSE_STRATEGY_KEY, REUSE_SILENT.name());
        created.save(fileReader);

        var linkFile = LinkFile.load(source);
        linkFile.appendEntry("source/v1/ver2.gorz", linkFile.getLatestEntry().md5(), "same data", fileReader);
        linkFile.rollbackLatestEntry();
        linkFile.save(fileReader);

        assertEquals(1, LinkFile.load(source).getEntriesCount());
    }

    @Test
    public void testReuseSilentOlderMatchCreatesNewEntryWithExistingUrl() {
        LinkFile linkFile = LinkFile.create(source, v1LinkFileContent);
        linkFile.getMeta().setProperty(LinkFileMeta.HEADER_REUSE_STRATEGY_KEY, REUSE_SILENT.name());
        var oldest = linkFile.getEntries().get(0);

        linkFile.appendEntry(oldest.url(), oldest.md5(), "back to ver1", fileReader);

        assertEquals(3, linkFile.getEntriesCount());
        assertEquals(oldest.url(), linkFile.getLatestEntry().url());
        assertEquals("back to ver1", infoText(linkFile.getLatestEntry()));
    }

    @Test
    public void testNoReuseHeaderOptsOutOfDefault() {
        LinkFile linkFile = LinkFile.create(source, v1LinkFileContent);
        linkFile.getMeta().setProperty(LinkFileMeta.HEADER_REUSE_STRATEGY_KEY, NO_REUSE.name());
        var latestBefore = linkFile.getLatestEntry();

        linkFile.appendEntry(latestBefore.url(), latestBefore.md5(), "same data", fileReader);

        assertEquals(3, linkFile.getEntriesCount());
        assertEquals(latestBefore.serial() + 1, linkFile.getLatestEntry().serial());
    }

    @Test
    public void testLatestEntryNeverGarbageCollected() throws IOException {
        // A reused latest entry keeps its original timestamp, so it can be older than ENTRIES_AGE_MAX.
        LinkFile linkFile = LinkFile.create(source, v1LinkFileContent);
        linkFile.setEntriesCountMin(0);
        linkFile.setEntriesAgeMin(0);
        linkFile.setEntriesAgeMax(1000);
        linkFile.save(fileReader);

        var saved = LinkFile.load(source);
        assertEquals(1, saved.getEntriesCount());
        assertEquals(linkFile.getLatestEntry().url(), saved.getLatestEntry().url());
    }

    @Test
    public void testManagedGcKeepsDataSharedWithRetainedEntry() throws IOException {
        // ver1, ver2, then ver1's data again (REUSE of an older match): GC of the oldest entry must not
        // delete ver1's data, which the latest entry still points at.
        LinkFile linkFile = LinkFile.create(source, v1LinkFileContent);
        linkFile.appendEntry("source/v1/ver1.gorz", linkFile.getEntries().get(0).md5(), "ver1 again", fileReader);
        linkFile.setEntriesCountMax(2);
        linkFile.setEntriesCountMin(0);
        linkFile.setEntriesAgeMin(0);
        linkFile.getMeta().setProperty(LinkFileMeta.HEADER_DATA_LIFECYCLE_MANAGED_KEY, "true");

        FileReader mockReader = mock(FileReader.class);
        StreamSource mockDeletedSource = mock(StreamSource.class);
        when(mockReader.resolveUrl(anyString())).thenReturn(mockDeletedSource);
        when(mockDeletedSource.exists()).thenReturn(true);

        linkFile.save(mockReader);

        verify(mockReader, after(500).never()).resolveUrl(contains("ver1.gorz"));
    }

    // --- ENGKNOW-4417 review: regression tests ---

    @Test
    public void testRollbackAfterIdenticalUpdateKeepsLatestData() throws IOException {
        // v1 (A), v2 (B), identical B update: rollback undoes the update, not v2.
        LinkFile.create(source, v1LinkFileContent).save(fileReader);
        var linkFile = LinkFile.load(source);
        var v2 = linkFile.getLatestEntry();
        linkFile.appendEntry(v2.url(), v2.md5(), "", fileReader);
        linkFile.appendEntry(v2.url(), v2.md5(), "", fileReader);
        linkFile.save(fileReader);
        // The first save raised the file serial to 3, so the updates get 4 and 5.
        assertEquals(5, LinkFile.load(source).getLatestEntry().serial());

        linkFile = LinkFile.load(source);
        assertTrue(linkFile.rollbackLatestEntry());
        linkFile.save(fileReader);
        linkFile = LinkFile.load(source);
        assertEquals(2, linkFile.getEntriesCount());
        assertEquals(v2, linkFile.getLatestEntry());

        assertTrue(linkFile.rollbackLatestEntry());
        assertEquals(1, linkFile.getEntriesCount());
        assertEquals("source/v1/ver1.gorz", linkFile.getLatestEntry().url());
    }

    @Test
    public void testRollbackOfOnlyEntryUndoesIdenticalUpdates() {
        // a.gor (serial 1), identical rewrites up to serial 8: rollback must not empty the link.
        LinkFile linkFile = LinkFile.createV1(source, "");
        linkFile.appendEntry("a.gor", "X", "first", fileReader);
        for (int i = 0; i < 7; i++) {
            linkFile.appendEntry("a.gor", "X", "", fileReader);
        }
        assertEquals(8, linkFile.getLatestEntry().serial());
        assertEquals("1", originalSerial(linkFile.getLatestEntry()));

        assertEquals(new LinkFile.RollbackResult(false, 7), linkFile.rollbackLatest());
        assertEquals(1, linkFile.getEntriesCount());
        assertEquals(1, linkFile.getLatestEntry().serial());
        assertNull(originalSerial(linkFile.getLatestEntry()));
        assertEquals("first", infoText(linkFile.getLatestEntry()));

        assertEquals(new LinkFile.RollbackResult(true, 0), linkFile.rollbackLatest());
        assertEquals(0, linkFile.getEntriesCount());
    }

    @Test
    public void testRollbackWithInvalidOriginalSerialFails() {
        LinkFile linkFile = LinkFile.create(source, """
                ## VERSION = 1
                #FILE\tTIMESTAMP\tMD5\tSERIAL\tINFO
                source/v1/ver1.gorz\t2024-12-15T11:21:30.790Z\tABCDEAF13422\t3\tORIGINAL_SERIAL=x
                """);

        assertThrows(GorResourceException.class, linkFile::rollbackLatest);
        assertEquals(1, linkFile.getEntriesCount());
    }

    @Test
    public void testRollbackWithoutIdenticalUpdatesRemovesEntry() {
        LinkFile linkFile = LinkFile.create(source, v1LinkFileContent);

        assertEquals(new LinkFile.RollbackResult(true, 0), linkFile.rollbackLatest());
        assertEquals(1, linkFile.getEntriesCount());
    }

    @Test
    public void testIdenticalUpdatesMergeInfoKeys() {
        LinkFile linkFile = LinkFile.createV1(source, "");
        linkFile.appendEntry("a.gor", "X", "RUN=1;INFO=first", fileReader);
        linkFile.appendEntry("a.gor", "X", "RUN=2", fileReader);
        linkFile.appendEntry("a.gor", "X", "ORIGINAL_SERIAL=99;IDENTICAL_UPDATES=99;INFO=third", fileReader);  // User can't set the markers.

        assertEquals("RUN=2;ORIGINAL_SERIAL=1;IDENTICAL_UPDATES=2;INFO=third", linkFile.getLatestEntry().info());
    }

    @Test
    public void testInfoWithoutKeyIsReadAsInfo() {
        assertEquals(java.util.Map.of("INFO", "Some info"), LinkFileEntryInfo.parse("Some info"));
        assertEquals(java.util.Map.of("INFO", "a=b c;d"), LinkFileEntryInfo.parse("a=b c;d"));
        assertEquals(java.util.Map.of("K", "v", "INFO", "a;b=c"), LinkFileEntryInfo.parse("K=v;INFO=a;b=c"));
        assertTrue(LinkFileEntryInfo.parse("").isEmpty());
    }

    @Test
    public void testIdenticalUpdateOfOldFreeTextInfo() {
        // Entries written before the key=value format keep their text, read as INFO.
        LinkFile linkFile = LinkFile.create(source, """
                ## VERSION = 1
                #FILE\tTIMESTAMP\tMD5\tSERIAL\tINFO
                source/v1/ver1.gorz\t2024-12-15T11:21:30.790Z\tABCDEAF13422\t1\tSome info
                """);
        assertEquals("Some info", linkFile.getLatestEntry().info());

        linkFile.appendEntry("source/v1/ver1.gorz", "ABCDEAF13422", "", fileReader);

        assertEquals("ORIGINAL_SERIAL=1;IDENTICAL_UPDATES=1;INFO=Some info", linkFile.getLatestEntry().info());
        assertEquals(new LinkFile.RollbackResult(false, 1), linkFile.rollbackLatest());
        assertEquals("INFO=Some info", linkFile.getLatestEntry().info());
    }

    @Test
    public void testNewEntryInfoIsKeyValue() {
        LinkFile linkFile = LinkFile.createV1(source, "");
        linkFile.appendEntry("a.gor", "X", "free text; with = signs", fileReader);
        linkFile.appendEntry("b.gor", "Y", "K1=v1;K2=v2", fileReader);

        assertEquals("INFO=free text; with = signs", linkFile.getEntries().get(0).info());
        assertEquals("K1=v1;K2=v2", linkFile.getEntries().get(1).info());
    }

    @Test
    public void testDefaultReuseNewUrlSameMd5AddsEntryUnmanaged() {
        LinkFile linkFile = LinkFile.create(source, v1LinkFileContent);
        var latestBefore = linkFile.getLatestEntry();

        linkFile.appendEntry("source/v1/data_v2.gorz", latestBefore.md5(), "", fileReader);

        assertEquals(3, linkFile.getEntriesCount());
        assertEquals("source/v1/data_v2.gorz", linkFile.getLatestEntry().url());
    }

    @Test
    public void testDefaultReuseDoesNotPointAtOverwrittenData() {
        // a.gor (X), a.gor overwritten (Y), b.gor (X): a.gor now holds Y, so b.gor must be used.
        LinkFile linkFile = LinkFile.createV1(source, "");
        linkFile.appendEntry("a.gor", "X", "", fileReader);
        linkFile.appendEntry("a.gor", "Y", "", fileReader);
        linkFile.appendEntry("b.gor", "X", "", fileReader);

        assertEquals(3, linkFile.getEntriesCount());
        assertEquals("b.gor", linkFile.getLatestEntry().url());
        assertEquals("X", linkFile.getLatestEntry().md5());
    }

    @Test
    public void testReuseOlderMatchSameUrlReusesData() {
        // a.gor (X), a.gor (Y), a.gor (X): a.gor holds X again, reusing the first entry is safe.
        LinkFile linkFile = LinkFile.createV1(source, "");
        linkFile.appendEntry("a.gor", "X", "", fileReader);
        linkFile.appendEntry("a.gor", "Y", "", fileReader);
        linkFile.appendEntry("a.gor", "X", "back", fileReader);

        assertEquals(3, linkFile.getEntriesCount());
        assertEquals("a.gor", linkFile.getLatestEntry().url());
        assertEquals("back", infoText(linkFile.getLatestEntry()));
    }

    @Test
    public void testReuseSilentSavesEntryAddedBeforeNoOp() throws IOException {
        var created = LinkFile.create(source, v1LinkFileContent);
        created.getMeta().setProperty(LinkFileMeta.HEADER_REUSE_STRATEGY_KEY, REUSE_SILENT.name());
        created.save(fileReader);

        var linkFile = LinkFile.load(source);
        linkFile.appendEntry("source/v1/ver3.gorz", "NEWMD5", "new data", fileReader);
        linkFile.appendEntry("source/v1/ver3.gorz", "NEWMD5", "same data", fileReader);
        linkFile.save(fileReader);

        var saved = LinkFile.load(source);
        assertEquals(3, saved.getEntriesCount());
        assertEquals("NEWMD5", saved.getLatestEntry().md5());
    }

    @Test
    public void testReuseSilentSavesContentNotFromSource() throws IOException {
        LinkFile.create(source, v1LinkFileContent).save(fileReader);

        var other = """
                ## SERIAL = 5
                ## VERSION = 1
                ## REUSE_STRATEGY = REUSE_SILENT
                #FILE\tTIMESTAMP\tMD5\tSERIAL\tINFO
                source/v1/other.gorz\t2024-12-15T11:21:30.790Z\tOTHERMD5\t1\t
                """;
        var linkFile = LinkFile.create(source, other);
        linkFile.appendEntry("source/v1/other.gorz", "OTHERMD5", "", fileReader);
        linkFile.save(fileReader);

        var saved = LinkFile.load(source);
        assertEquals(1, saved.getEntriesCount());
        assertEquals("source/v1/other.gorz", saved.getLatestEntry().url());
    }

    @Test
    public void testReuseSilentNoOpStillGarbageCollects() throws IOException {
        Files.writeString(Path.of(source.getFullPath()), """
                ## SERIAL = 2
                ## VERSION = 1
                ## REUSE_STRATEGY = REUSE_SILENT
                ## ENTRIES_COUNT_MIN = 0
                ## ENTRIES_AGE_MIN = 0
                ## ENTRIES_AGE_MAX = 1000
                #FILE\tTIMESTAMP\tMD5\tSERIAL\tINFO
                source/v1/ver1.gorz\t2024-12-15T11:21:30.790Z\tABCDEAF13422\t1\t
                source/v1/ver2.gorz\t2024-12-15T23:25:24.533Z\t334DEAF13422\t2\t
                """);

        var linkFile = LinkFile.load(source);
        linkFile.appendEntry("source/v1/ver2.gorz", "334DEAF13422", "", fileReader);
        linkFile.save(fileReader);

        var saved = LinkFile.load(source);
        assertEquals(1, saved.getEntriesCount());
        assertEquals("source/v1/ver2.gorz", saved.getLatestEntry().url());
    }

    @Test
    public void testReuseMd5MatchIgnoresCase() {
        LinkFile linkFile = LinkFile.create(source, v1LinkFileContent);
        var latestBefore = linkFile.getLatestEntry();

        linkFile.appendEntry(latestBefore.url(), latestBefore.md5().toLowerCase(), "", fileReader);

        assertEquals(2, linkFile.getEntriesCount());
        assertEquals(latestBefore.serial() + 1, linkFile.getLatestEntry().serial());
    }

    @Test
    public void testManagedSameUrlMd5DifferentCaseIsNotDuplicate() {
        LinkFile linkFile = LinkFile.create(source, v1LinkFileContent);
        linkFile.getMeta().setProperty(LinkFileMeta.HEADER_DATA_LIFECYCLE_MANAGED_KEY, "true");
        var latestBefore = linkFile.getLatestEntry();

        linkFile.appendEntry(latestBefore.url(), latestBefore.md5().toLowerCase(), "", fileReader);  // Must not throw.

        assertEquals(2, linkFile.getEntriesCount());
    }

    @Test
    public void testReuseSilentRetriesSaveAfterFailedClose() throws IOException {
        // Close commits an atomic write: a failed close must leave the content unsaved, so the retry writes.
        var linkPath = workPath.resolve("close_fails.link");
        var writes = new java.util.concurrent.atomic.AtomicInteger();
        var failingSource = new FileSource(linkPath.toString()) {
            @Override
            public java.io.OutputStream getOutputStream(boolean append) {
                var out = super.getOutputStream(append);
                boolean fail = writes.incrementAndGet() == 1;
                return new java.io.FilterOutputStream(out) {
                    @Override
                    public void close() throws IOException {
                        super.close();
                        if (fail) throw new IOException("commit failed");
                    }
                };
            }
        };
        var linkFile = LinkFile.create(failingSource, v1LinkFileContent);
        linkFile.getMeta().setProperty(LinkFileMeta.HEADER_REUSE_STRATEGY_KEY, REUSE_SILENT.name());
        assertThrows(GorResourceException.class, () -> linkFile.save(fileReader));

        linkFile.appendEntry("source/v1/ver2.gorz", "334DEAF13422", "", fileReader);
        linkFile.save(fileReader);

        assertEquals(2, writes.get());
    }

    // --- ENGKNOW-4431: strictly growing serials ---

    @Test
    public void testAppendAfterRollbackGetsNewSerial() throws IOException {
        // v1, v2, v3 (serial 3), roll back v3, append v4: v4 must not reuse serial 3.
        LinkFile linkFile = LinkFile.create(source, v1LinkFileContent);
        linkFile.appendEntry("source/v1/ver3.gorz", "AAA", "", fileReader).save(fileReader);
        linkFile = LinkFile.load(source);
        assertEquals(3, linkFile.getLatestEntry().serial());
        assertEquals(3, linkFile.getSerial());

        linkFile.rollbackLatest();
        linkFile.save(fileReader);
        linkFile = LinkFile.load(source);
        assertEquals("Every save raises the file serial", 4, linkFile.getSerial());

        linkFile.appendEntry("source/v1/ver4.gorz", "BBB", "", fileReader).save(fileReader);
        linkFile = LinkFile.load(source);
        assertEquals("Serial must be above any serial used before", 5, linkFile.getLatestEntry().serial());
        assertEquals(5, linkFile.getSerial());
        assertTrue(linkFile.checkIntegrity().isEmpty());
    }

    @Test
    public void testFileSerialNotBelowLatestEntrySerial() throws IOException {
        // Older file whose header serial lags the entries.
        LinkFile linkFile = LinkFile.create(source, v1LinkFileContent.replace("## SERIAL = 2", "## SERIAL = 0"));
        linkFile.appendEntry("source/v1/ver3.gorz", "AAA", "", fileReader).save(fileReader);
        linkFile = LinkFile.load(source);
        assertEquals(3, linkFile.getLatestEntry().serial());
        assertEquals(3, linkFile.getSerial());
    }

    @Test
    public void testAppendEntryWithMinSerial() throws IOException {
        LinkFile linkFile = LinkFile.create(source, v1LinkFileContent);
        linkFile.appendEntry("source/v1/ver3.gorz", "AAA", "", 10, fileReader).save(fileReader);
        linkFile = LinkFile.load(source);
        assertEquals(10, linkFile.getLatestEntry().serial());
        assertEquals(10, linkFile.getSerial());

        // A lower minimum does not lower the serial.
        linkFile.appendEntry("source/v1/ver4.gorz", "BBB", "", 1, fileReader).save(fileReader);
        assertEquals(11, LinkFile.load(source).getLatestEntry().serial());
    }

    @Test
    public void testIdenticalUpdatesCountedAcrossSerialGap() throws IOException {
        // A rollback leaves a gap between the file serial and the latest entry: identical updates still count 1 each.
        LinkFile linkFile = LinkFile.create(source, v1LinkFileContent);
        linkFile.appendEntry("source/v1/ver3.gorz", "AAA", "", fileReader).save(fileReader);
        linkFile = LinkFile.load(source);
        linkFile.rollbackLatest();
        linkFile.save(fileReader);

        linkFile = LinkFile.load(source);
        var v2 = linkFile.getLatestEntry();
        linkFile.appendEntry(v2.url(), v2.md5(), "", fileReader);
        linkFile.appendEntry(v2.url(), v2.md5(), "", fileReader);
        linkFile.save(fileReader);

        linkFile = LinkFile.load(source);
        assertTrue("Serial above the rolled back one", linkFile.getLatestEntry().serial() > 4);
        assertEquals(new LinkFile.RollbackResult(false, 2), linkFile.rollbackLatest());
        assertEquals(v2.serial(), linkFile.getLatestEntry().serial());
    }

    private static String infoText(LinkFileEntry entry) {
        return LinkFileEntryInfo.parse(entry.info()).getOrDefault(LinkFileEntryInfo.KEY_INFO, "");
    }

    private static String originalSerial(LinkFileEntry entry) {
        return LinkFileEntryInfo.parse(entry.info()).get(LinkFileEntryInfo.KEY_ORIGINAL_SERIAL);
    }

    private static void assertLatestSerialBumped(LinkFileEntry before, LinkFileEntry after, String expectedInfo) {
        assertLatestSerialBumped(before, after, expectedInfo, before.serial() + 1);
    }

    private static void assertLatestSerialBumped(LinkFileEntry before, LinkFileEntry after, String expectedInfo,
                                                 int expectedSerial) {
        assertEquals(before.url(), after.url());
        assertEquals(before.timestamp(), after.timestamp());
        assertEquals(before.md5(), after.md5());
        assertEquals(expectedInfo, infoText(after));
        assertEquals(Integer.toString(before.serial()), originalSerial(after));
        assertEquals(expectedSerial, after.serial());
    }

    private ReuseStrategySetupResult setupReuseStrategyTest(LinkFileV1.LinkReuseStrategy reuseStrategy, boolean lifecycleManaged) throws IOException {
        return setupReuseStrategyTest(reuseStrategy, lifecycleManaged, null);
    }

    /**
     * Append the latest entry's MD5 with url (or a new file if null).
     */
    private ReuseStrategySetupResult setupReuseStrategyTest(LinkFileV1.LinkReuseStrategy reuseStrategy, boolean lifecycleManaged,
                                                            String url) throws IOException {
        LinkFile linkFile = LinkFile.create(source, v1LinkFileContent);
        linkFile.getMeta().setProperty(LinkFileMeta.HEADER_REUSE_STRATEGY_KEY, reuseStrategy.name());
        linkFile.getMeta().setProperty(LinkFileMeta.HEADER_DATA_LIFECYCLE_MANAGED_KEY, String.valueOf(lifecycleManaged));

        int initialCount = linkFile.getEntriesCount();
        var latestBefore = linkFile.getLatestEntry();

        Path newFile = workPath.resolve("ver3.gor");
        Files.writeString(newFile, "#Chrom\tPos\nchr1\t100\n");

        linkFile.appendEntry(url != null ? url : newFile.toString(), "334DEAF13422", "new entry info", fileReader);

        return new ReuseStrategySetupResult(linkFile, initialCount, latestBefore, newFile);
    }
}
