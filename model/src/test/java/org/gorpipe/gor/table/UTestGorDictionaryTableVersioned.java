/*
 *  BEGIN_COPYRIGHT
 *
 *  Copyright (C) 2011-2013 deCODE genetics Inc.
 *  Copyright (C) 2013-2019 WuXi NextCode Inc.
 *  All Rights Reserved.
 *
 *  GORpipe is free software: you can redistribute it and/or modify
 *  it under the terms of the AFFERO GNU General Public License as published by
 *  the Free Software Foundation.
 *
 *  GORpipe is distributed "AS-IS" AND WITHOUT ANY WARRANTY OF ANY KIND,
 *  INCLUDING ANY IMPLIED WARRANTY OF MERCHANTABILITY,
 *  NON-INFRINGEMENT, OR FITNESS FOR A PARTICULAR PURPOSE. See
 *  the AFFERO GNU General Public License for the complete license terms.
 *
 *  You should have received a copy of the AFFERO GNU General Public License
 *  along with GORpipe.  If not, see <http://www.gnu.org/licenses/agpl-3.0.html>
 *
 *  END_COPYRIGHT
 */

package org.gorpipe.gor.table;

import org.apache.commons.io.FileUtils;
import org.gorpipe.exceptions.GorResourceException;
import org.gorpipe.gor.driver.DataSource;
import org.gorpipe.gor.driver.linkfile.LinkFile;
import org.gorpipe.gor.driver.meta.SourceReference;
import org.gorpipe.gor.driver.providers.stream.sources.file.FileSource;
import org.gorpipe.gor.model.DriverBackedFileReader;
import org.gorpipe.gor.table.dictionary.gor.GorDictionaryTable;
import org.gorpipe.gor.table.lock.ExclusiveFileTableLock;
import org.gorpipe.gor.table.lock.TableTransaction;
import org.gorpipe.gor.table.util.PathUtils;
import org.gorpipe.test.utils.FileTestUtils;
import org.junit.*;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.gorpipe.gor.table.dictionary.gor.GorDictionaryTableMeta.HEADER_BUCKETIZE_KEY;

/**
 * Unit tests for gor table.
 * <p>
 * Created by gisli on 03/01/16.
 */
public class UTestGorDictionaryTableVersioned {

    private static Path tableWorkDir;
    private static String gort1;

    @Before
    public void setUp() throws Exception {
        tableWorkDir = Files.createTempDirectory("UnitTestGorTableWorkDir");

        for (int i = 1; i < 25; i++) {
            Files.createFile(tableWorkDir.resolve(String.format("filepath%d.gor", i)));
        }

        gort1 = "filepath1.gor\n" +
                "filepath2.gor\ttagA\n" +
                "filepath3.gor\ttagB\n" +
                "filepath4.gor\t\tchr1\t10000\tchr1\t30000\ttagD,tagE\n" +
                "filepath5.gor\ttagF\tchr1\t10000\tchr1\t20000\t\n" +
                "filepath6.gor\ttagF\tchr1\t30000\tchr2\t10000\t\n" +
                "filepath7.gor\t\tchr3\t10000\tchr4\t10000\ttagF1,tagF2\n" +
                "filepath8.gor\ttagA\n" +
                "filepath9.gor|bucket1\ttagG\n" +
                "filepath10.gor|bucket1\ttagH\n" +
                "filepath11.gor|bucket2\ttagI\n" +
                "filepath12.gor|bucket2\t\tchr1\t1\tchr2\t20000\ttagJ,tagK\n" +
                "filepath13.gor|bucket2\n" +
                "filepath14.gor|D|bucket2\ttagL\n" +
                "filepath15.gor|D|bucket2\n" +
                "filepath16.gor\ttagD\n" +
                "filepath17.gor\ttagB\n" +
                "filepath18.gor\t\t\t\t\t\ttagJ,tagM\n" +
                "filepath19.gor\ttagK\n";
    }

    @AfterClass
    public static void tearDown() throws Exception {
        FileUtils.deleteDirectory(tableWorkDir.toFile());
    }

    @Test
    public void testTableCreation() {
        String tableName = "gortable_table_creation";
        Path gordFile = tableWorkDir.resolve(tableName + ".gord");

        GorDictionaryTable dict = new GorDictionaryTable.Builder<>(PathUtils.markAsFolder(gordFile.toString())).build();
        dict.save();

        Assert.assertEquals("Path check failed", gordFile.toAbsolutePath(), Path.of(dict.getFolderPath()));

        dict = new GorDictionaryTable.Builder<>(gordFile).build();
        Assert.assertEquals("Path check failed", gordFile.toAbsolutePath(), Path.of(dict.getFolderPath()));

        Assert.assertEquals(null, dict.getBooleanConfigTableProperty(HEADER_BUCKETIZE_KEY, null));
    }


    @Test
    public void testTableSaveLoad() throws IOException {
        String tableName = "gortable_table_load";
        Path gordFile = tableWorkDir.resolve(tableName + ".gord");
        Files.createDirectory(gordFile);
        Files.write(gordFile.resolve("version.v1.gord"), gort1.getBytes());
        Files.write(gordFile.resolve("thedict.gord.link"), "## VERSION = 1\nversion.v1.gord".getBytes());

        GorDictionaryTable dict = new GorDictionaryTable.Builder<>(gordFile).build();
        dict.save();

        Assert.assertNotEquals(gordFile.resolve("thedict.v1.gord"), dict.getPath());
        String savedContent = Files.readString(Path.of(dict.getPath()));
        Assert.assertEquals("Content not loaded or saved correctly", gort1, savedContent);
    }

    @Test
    public void testRepeatedSaves() {
        String tableName = "gortable_repeated_saves";
        Path gordFile = new File(tableWorkDir.toFile(), tableName + ".gord").toPath();

        GorDictionaryTable dict = new GorDictionaryTable.Builder<>(gordFile).embeddedHeader(false).build();
        dict.save();
        dict.save();

        GorDictionaryTable dict2 = new GorDictionaryTable.Builder<>(gordFile).embeddedHeader(false).build();
        dict2.reload();
        Assert.assertEquals("Dicts are different", dict.getEntries(), dict2.getEntries());
    }

    @Test
    public void testCreateSimple() {
        // Add one file.
        String tableName = "gortable_create_simple";
        String dataFileName = Paths.get("../tests/data/gor/genes.gor").toAbsolutePath().toString();
        GorDictionaryTable dict = new GorDictionaryTable.Builder<>(
                PathUtils.markAsFolder(tableWorkDir.resolve(tableName + ".gord").toString())).build();

        dict.insert(dataFileName);
        dict.save();

        Assert.assertTrue("BaseTable file was not created", Files.exists(Path.of(dict.getPath())));
        Assert.assertTrue("Link file was not created", Files.exists(Path.of(dict.getLinkPath())));

        Assert.assertFalse("Logging dir should not be created", new File(tableWorkDir.toFile(), tableName + ".log").exists());
        Assert.assertArrayEquals("Columns def not correct", new String[]{"Chrom", "gene_start", "gene_end", "Gene_Symbol"}, dict.getColumns());
    }

    @Test
    public void testReloadMovesToNewestLinkVersion() throws IOException {
        Path gordFile = createLinkTable("gortable_reload_newest");

        GorDictionaryTable stale = new GorDictionaryTable.Builder<>(gordFile).build();
        GorDictionaryTable other = new GorDictionaryTable.Builder<>(gordFile).build();
        String staleVersion = stale.getPath();
        String staleId = stale.getId();

        writeInTransaction(other, "b.gor", "tagB");
        Assert.assertNotEquals("Commit should create a new version", staleVersion, other.getPath());

        // A reader's reload keeps the loaded version (no link reads per read transaction).
        stale.reload();
        Assert.assertEquals(staleVersion, stale.getPath());

        stale.reloadLatest();

        Assert.assertEquals("Reload should move to the newest version in the link", other.getPath(), stale.getPath());
        Assert.assertNotEquals("Id should follow the new version", staleId, stale.getId());
        Assert.assertEquals("Reload should see the newer version's entries", 2, stale.getEntries().size());
    }

    @Test
    public void testStaleWriterKeepsNewerCommit() throws IOException {
        Path gordFile = createLinkTable("gortable_stale_writer");

        // Both writers load the table before either commits.
        GorDictionaryTable writer1 = new GorDictionaryTable.Builder<>(gordFile).build();
        GorDictionaryTable writer2 = new GorDictionaryTable.Builder<>(gordFile).build();

        writeInTransaction(writer2, "b.gor", "tagB");
        writeInTransaction(writer1, "c.gor", "tagC");

        GorDictionaryTable fresh = new GorDictionaryTable.Builder<>(gordFile).build();
        Assert.assertEquals("Commit of the other writer was lost",
                Set.of("tagA", "tagB", "tagC"),
                fresh.getEntries().stream().map(e -> e.getAlias()).collect(Collectors.toSet()));
    }

    @Test
    public void testReloadSeesVersionFromOtherProcessV1Link() throws IOException {
        testReloadSeesVersionFromOtherProcess("gortable_other_process_v1",
                "## VERSION = 1\nversion.v1.gord", "## VERSION = 1\nversion.v1.gord\nversion.v2.gord");
    }

    @Test
    public void testReloadSeesVersionFromOtherProcessV0Link() throws IOException {
        testReloadSeesVersionFromOtherProcess("gortable_other_process_v0", "version.v1.gord", "version.v2.gord");
    }

    private void testReloadSeesVersionFromOtherProcess(String tableName, String link, String newLink) throws IOException {
        Path gordFile = createLinkTable(tableName);
        Files.write(gordFile.resolve("thedict.gord.link"), link.getBytes());

        GorDictionaryTable stale = new GorDictionaryTable.Builder<>(gordFile).build();
        Assert.assertEquals(1, stale.getEntries().size());

        // Another process (other node, gormanager CLI) commits by writing files, not through this JVM.
        Files.write(gordFile.resolve("version.v2.gord"), "a.gor\ttagA\nb.gor\ttagB\n".getBytes());
        Files.write(gordFile.resolve("thedict.gord.link"), newLink.getBytes());

        stale.reloadLatest();

        Assert.assertEquals("Reload should move to the version the other process wrote",
                gordFile.resolve("version.v2.gord").toString(), stale.getPath());
        Assert.assertEquals(2, stale.getEntries().size());
    }

    @Test
    public void testReloadSeesVersionFromOtherProcessProjectRelativePath() throws IOException {
        String tableName = "gortable_other_process_relative";
        Path gordFile = createLinkTable(tableName);
        Files.write(gordFile.resolve("thedict.gord.link"), "version.v1.gord".getBytes());

        // As the table service: reader rooted at the project, table path relative to it.
        var reader = new DriverBackedFileReader("", tableWorkDir.toString());
        GorDictionaryTable stale = new GorDictionaryTable.Builder<>(tableName + ".gord").fileReader(reader).build();
        Assert.assertEquals(1, stale.getEntries().size());

        Files.write(gordFile.resolve("version.v2.gord"), "a.gor\ttagA\nb.gor\ttagB\n".getBytes());
        Files.write(gordFile.resolve("thedict.gord.link"), "version.v2.gord".getBytes());

        stale.reloadLatest();

        Assert.assertEquals("Reload should move to the version the other process wrote",
                gordFile.resolve("version.v2.gord").toString(), stale.getPath());
        Assert.assertEquals(2, stale.getEntries().size());
    }

    @Test
    public void testReloadFailsWhenLinkCanNotBeResolved() throws IOException {
        Path gordFile = createLinkTable("gortable_link_error");
        var reader = new FailingLinkReader();
        GorDictionaryTable table = new GorDictionaryTable.Builder<>(gordFile).fileReader(reader).build();
        String version = table.getPath();

        reader.failLinks = true;

        // Readers do not read the link, so a link error does not fail them.
        try (TableTransaction trans = TableTransaction.openReadTransaction(ExclusiveFileTableLock.class, table,
                table.getName(), Duration.ofSeconds(10))) {
            Assert.assertEquals(1, table.getEntries().size());
        }

        // A writer fails: staying on the loaded version would let it save over a newer one.
        Assert.assertThrows(GorResourceException.class, () -> writeInTransaction(table, "b.gor", "tagB"));
        Assert.assertThrows(GorResourceException.class, table::reloadLatest);
        Assert.assertEquals(version, table.getPath());
    }

    /** Reader whose link file resolution fails on demand (as a storage or permission error would). */
    private static class FailingLinkReader extends DriverBackedFileReader {
        volatile boolean failLinks = false;

        FailingLinkReader() {
            super("");
        }

        @Override
        public DataSource resolveUrl(SourceReference sourceReference) {
            if (failLinks && sourceReference.getUrl().endsWith(".link")) {
                throw new GorResourceException("Simulated failure", sourceReference.getUrl());
            }
            return super.resolveUrl(sourceReference);
        }
    }

    @Test
    public void testReloadAfterOwnCommitKeepsVersionAndEntries() throws IOException {
        Path gordFile = createLinkTable("gortable_own_commit");

        GorDictionaryTable table = new GorDictionaryTable.Builder<>(gordFile).build();
        String idBeforeCommit = table.getId();
        writeInTransaction(table, "b.gor", "tagB");
        String committed = table.getPath();
        String id = table.getId();
        Assert.assertNotEquals("Commit moves to a new version, so the id must follow", idBeforeCommit, id);

        table.reloadLatest();

        Assert.assertEquals("Own commit should already be the newest version", committed, table.getPath());
        Assert.assertEquals("Id should not change when the version does not", id, table.getId());
        Assert.assertEquals(2, table.getEntries().size());
    }

    @Test
    public void testStaleWriterKeepsNewerCommitProjectReader() throws IOException {
        String tableName = "gortable_stale_writer_project";
        String table = createLinkTable(tableName).toString();
        // Reader rooted at the project, as the table service, absolute table path (relative: see
        // testStaleWriterKeepsNewerCommitProjectRelativePath).
        var reader = new DriverBackedFileReader("", tableWorkDir.toString());

        GorDictionaryTable writer1 = new GorDictionaryTable.Builder<>(table).fileReader(reader).build();
        GorDictionaryTable writer2 = new GorDictionaryTable.Builder<>(table).fileReader(reader).build();

        writeInTransaction(writer2, "b.gor", "tagB");
        String committed = writer2.getPath();
        writer2.reloadLatest();
        Assert.assertEquals("Own commit should already be the newest version", committed, writer2.getPath());

        writeInTransaction(writer1, "c.gor", "tagC");

        GorDictionaryTable fresh = new GorDictionaryTable.Builder<>(table).fileReader(reader).build();
        Assert.assertEquals("Commit of the other writer was lost",
                Set.of("tagA", "tagB", "tagC"),
                fresh.getEntries().stream().map(e -> e.getAlias()).collect(Collectors.toSet()));
    }

    @Test
    public void testStaleWriterKeepsNewerCommitProjectRelativePath() throws IOException {
        String tableName = "gortable_stale_writer_relative";
        Path gordFile = createLinkTable(tableName);
        // As the table service: reader rooted at the project, table path relative to it (the process working
        // directory is not the project).
        var reader = new DriverBackedFileReader("", tableWorkDir.toString());
        String table = tableName + ".gord";

        GorDictionaryTable writer1 = new GorDictionaryTable.Builder<>(table).fileReader(reader).build();
        GorDictionaryTable writer2 = new GorDictionaryTable.Builder<>(table).fileReader(reader).build();

        writeInTransaction(writer2, "b.gor", "tagB");
        writeInTransaction(writer1, "c.gor", "tagC");

        // The new versions are in the table folder, and the link names them as a reader loading the table gets them.
        String committed = writer1.getPath();
        Assert.assertEquals(gordFile.resolve(PathUtils.getFileName(committed)).toString(), committed);
        Assert.assertTrue(Files.exists(Path.of(committed)));
        Assert.assertFalse(Files.exists(gordFile.resolve(tableName + ".gord")));

        GorDictionaryTable fresh = new GorDictionaryTable.Builder<>(table).fileReader(reader).build();
        Assert.assertEquals(committed, fresh.getPath());
        Assert.assertEquals("Commit of the other writer was lost",
                Set.of("tagA", "tagB", "tagC"),
                fresh.getEntries().stream().map(e -> e.getAlias()).collect(Collectors.toSet()));

        // The lock file is in the table folder under the project, not under the working directory.
        try (var lock = new ExclusiveFileTableLock(writer1, writer1.getName())) {
            Assert.assertEquals(gordFile.resolve(String.format(".%s.%s.excl.lock", writer1.getName(), writer1.getName())),
                    lock.getLockPath());
        }
    }

    @Test
    public void testReloadAfterOtherCommitChangesId() throws IOException {
        // Not a link table: the path stays, but the serial (part of the id) changes when another writer commits.
        Path gordFile = tableWorkDir.resolve("gortable_serial_id.gord");
        Files.write(gordFile, "a.gor\ttagA\n".getBytes());
        Files.write(tableWorkDir.resolve("b.gor"), "Chrom\tPos\nchr1\t1\n".getBytes());

        GorDictionaryTable stale = new GorDictionaryTable.Builder<>(gordFile).build();
        GorDictionaryTable other = new GorDictionaryTable.Builder<>(gordFile).build();
        String staleId = stale.getId();

        writeInTransaction(other, "b.gor", "tagB");
        stale.reload();

        Assert.assertEquals(stale.getPath(), other.getPath());
        Assert.assertNotEquals("Id should follow the new serial", staleId, stale.getId());
        Assert.assertEquals(other.getId(), stale.getId());
    }

    @Test
    public void testOwnCommitChangesId() throws IOException {
        // Not a link table: the path stays, but the commit changes the content and the serial (part of the id).
        Path gordFile = tableWorkDir.resolve("gortable_own_commit_id.gord");
        Files.write(gordFile, "a.gor\ttagA\n".getBytes());
        Files.write(tableWorkDir.resolve("b.gor"), "Chrom\tPos\nchr1\t1\n".getBytes());
        Files.write(tableWorkDir.resolve("c.gor"), "Chrom\tPos\nchr1\t1\n".getBytes());

        GorDictionaryTable writer = new GorDictionaryTable.Builder<>(gordFile).build();
        writeInTransaction(writer, "b.gor", "tagB");  // Gives a serial.
        String idBeforeCommit = writer.getId();

        writeInTransaction(writer, "c.gor", "tagC");
        String id = writer.getId();
        writer.reload();

        Assert.assertNotEquals("Id should follow the new serial", idBeforeCommit, id);
        Assert.assertEquals(id, writer.getId());
        Assert.assertEquals(new GorDictionaryTable.Builder<>(gordFile).build().getId(), id);
    }

    @Test
    public void testFirstTransactionKeepsInMemoryEntries() throws IOException {
        Path gordFile = createLinkTable("gortable_in_memory");
        writeInTransaction(new GorDictionaryTable.Builder<>(gordFile).build(), "b.gor", "tagB");  // Gives a serial.

        GorDictionaryTable table = new GorDictionaryTable.Builder<>(gordFile).build();
        table.insert("c.gor\ttagC");

        try (TableTransaction trans = TableTransaction.openReadTransaction(ExclusiveFileTableLock.class, table,
                table.getName(), Duration.ofSeconds(10))) {
            Assert.assertEquals("First reload should not drop entries of an unmoved table", 3, table.getEntries().size());
        }
    }

    @Test
    public void testRollbackAndRecommitClearsReaderEntries() throws IOException {
        Path gordFile = createLinkTable("gortable_rollback_recommit");
        writeInTransaction(new GorDictionaryTable.Builder<>(gordFile).build(), "b.gor", "tagB");
        writeInTransaction(new GorDictionaryTable.Builder<>(gordFile).build(), "c.gor", "tagC");

        GorDictionaryTable reader = new GorDictionaryTable.Builder<>(gordFile).build();
        Assert.assertTrue(reader.getAllActiveTags().contains("tagC"));
        String rolledBackVersion = reader.getPath();

        // Roll back the latest version, then commit another one from the version before it.
        var linkSource = new FileSource(gordFile.resolve("thedict.gord.link").toString());
        LinkFile link = LinkFile.load(linkSource);
        link.rollbackLatest();
        link.save(new DriverBackedFileReader(""));
        writeInTransaction(new GorDictionaryTable.Builder<>(gordFile).build(), "c.gor", "tagZ");

        reader.reloadLatest();

        Assert.assertNotEquals(rolledBackVersion, reader.getPath());
        Set<String> tags = reader.getAllActiveTags();
        Assert.assertTrue("Reader should see the new version's entries: " + tags, tags.contains("tagZ"));
        Assert.assertFalse("Reader should not keep the rolled back entries: " + tags, tags.contains("tagC"));
    }

    @Test
    public void testRollbackOverOlderVersionClearsReaderEntries() throws IOException {
        // Versions written before link and table serials were aligned: table serials (5000, 5001) far ahead of the
        // link serials (1, 2).  A recommit after rolling back v2 gets table serial 5001 again.
        Path gordFile = createLinkTable("gortable_rollback_older");
        Files.write(gordFile.resolve("version.v1.gord.meta"), "## SERIAL = 5000\n".getBytes());
        Files.write(gordFile.resolve("version.v2.gord"), "a.gor\ttagA\nc.gor\ttagC\n".getBytes());
        Files.write(gordFile.resolve("version.v2.gord.meta"), "## SERIAL = 5001\n".getBytes());
        Files.write(gordFile.resolve("thedict.gord.link"), ("## SERIAL = 2\n## VERSION = 1\n"
                + "#FILE\tTIMESTAMP\tMD5\tSERIAL\tINFO\n"
                + "version.v1.gord\t1734261690790\t\t1\t\n"
                + "version.v2.gord\t1734305124533\t\t2\t\n").getBytes());

        GorDictionaryTable reader = new GorDictionaryTable.Builder<>(gordFile).build();
        Assert.assertTrue(reader.getAllActiveTags().contains("tagC"));

        var linkSource = new FileSource(gordFile.resolve("thedict.gord.link").toString());
        LinkFile link = LinkFile.load(linkSource);
        link.rollbackLatest();
        link.save(new DriverBackedFileReader(""));
        GorDictionaryTable writer = new GorDictionaryTable.Builder<>(gordFile).build();
        writeInTransaction(writer, "b.gor", "tagZ");
        Assert.assertEquals("Same serial as the rolled back version", "5001", writer.getProperty("SERIAL"));

        reader.reloadLatest();

        Set<String> tags = reader.getAllActiveTags();
        Assert.assertTrue("Reader should see the new version's entries: " + tags, tags.contains("tagZ"));
        Assert.assertFalse("Reader should not keep the rolled back entries: " + tags, tags.contains("tagC"));
    }

    private Path createLinkTable(String tableName) throws IOException {
        Path gordFile = tableWorkDir.resolve(tableName + ".gord");
        Files.createDirectory(gordFile);
        for (String file : List.of("a.gor", "b.gor", "c.gor")) {
            Files.write(gordFile.resolve(file), "Chrom\tPos\nchr1\t1\n".getBytes());
        }
        Files.write(gordFile.resolve("version.v1.gord"), "a.gor\ttagA\n".getBytes());
        Files.write(gordFile.resolve("thedict.gord.link"), "## VERSION = 1\nversion.v1.gord".getBytes());
        return gordFile;
    }

    private static void writeInTransaction(GorDictionaryTable table, String file, String alias) {
        try (TableTransaction trans = TableTransaction.openWriteTransaction(ExclusiveFileTableLock.class, table,
                table.getName(), Duration.ofSeconds(10))) {
            table.insert(file + "\t" + alias);
            trans.commit();
        }
    }
}
