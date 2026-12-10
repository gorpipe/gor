package org.gorpipe.gor.table.provider;

import org.gorpipe.exceptions.GorDataException;
import org.gorpipe.gor.model.DriverBackedFileReader;
import org.gorpipe.gor.model.FileReader;
import org.gorpipe.gor.table.NorDictionaryTable;
import org.gorpipe.gor.table.dictionary.gor.GorDictionaryTable;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

/**
 * The selection the dictionary readers make from a table file ({@link TableSelection#ofGord},
 * {@link TableSelection#ofNord}), ENGKNOW-4448.
 */
public class UTestTableSelection {

    @Rule
    public TemporaryFolder workDir = new TemporaryFolder();

    private FileReader fileReader;
    private String gord;
    private String nord;

    @Before
    public void setUp() throws Exception {
        Path root = workDir.getRoot().toPath();
        gord = root.resolve("t.gord").toString();
        Files.writeString(Path.of(gord), "## SOURCE_COLUMN = PN\n"
                + "a.gor|bucket.gor\tA\n"
                + "b.gor|D|bucket.gor\tB\n"
                + "c.gor\tC\tchr1\t0\tchr2\t100\tC1,C2\n");
        nord = root.resolve("t.nord").toString();
        Files.writeString(Path.of(nord), "## LINE_FILTER = false\n#File\tPhenotype\na.tsv\tA\nb.tsv\tB\n");
        fileReader = new DriverBackedFileReader("", root + "/");
    }

    @Test
    public void gordSelectsBucketWithItsDeletedTags() throws Exception {
        StringBuilder lines = new StringBuilder("## SOURCE_COLUMN = PN\n");
        for (int i = 0; i < 10; i++) {
            lines.append("e").append(i).append(".gor|bucket.gor\tE").append(i).append("\n");
        }
        lines.append("x.gor|D|bucket.gor\tX\n");
        Files.writeString(Path.of(gord), lines);

        TableSelection selection = TableSelection.ofGord(new GorDictionaryTable(gord, fileReader), null, true, false);

        Assert.assertEquals(1, selection.sources().size());
        SelectedSource bucket = selection.sources().get(0);
        Assert.assertEquals("bucket.gor", bucket.content());
        Assert.assertTrue(bucket.sourceInserted());
        // The bucket's tags: of its active entries and (as the rows are in it) of its deleted one.
        Assert.assertEquals(11, bucket.tags().length);
        Assert.assertEquals(List.of("X"), List.copyOf(bucket.bucketDeletedTags()));
        Assert.assertTrue(selection.hasDeletedEntries());
        Assert.assertTrue(selection.hasActiveTags());
        Assert.assertEquals(10, selection.allActiveTags().size());
        Assert.assertFalse(selection.nothingSelected(Set.of("E1")));
        Assert.assertFalse(selection.nothingSelected(null));
        Assert.assertNull(selection.versionId());
    }

    @Test
    public void gordHeaderValuesComeFromTheTable() throws Exception {
        TableSelection selection = TableSelection.ofGord(new GorDictionaryTable(gord, fileReader), null, false, false);

        Assert.assertEquals("PN", selection.sourceColumn());
        Assert.assertTrue(selection.lineFilter());
        Assert.assertEquals(workDir.getRoot().toPath().toRealPath(), Path.of(selection.rootPath()).toRealPath());
    }

    @Test
    public void gordSelectsEntryFileWithoutBucketAccess() {
        TableSelection selection = TableSelection.ofGord(new GorDictionaryTable(gord, fileReader), Set.of("A"), false, false);

        SelectedSource entry = selection.sources().get(0);
        Assert.assertEquals("a.gor", entry.content());
        Assert.assertEquals("A", entry.alias());
        Assert.assertFalse(entry.sourceInserted());
        Assert.assertTrue(entry.bucketDeletedTags().isEmpty());
    }

    @Test
    public void gordEntryKeepsItsRangeAndTags() {
        TableSelection selection = TableSelection.ofGord(new GorDictionaryTable(gord, fileReader), Set.of("C2"), true, false);

        SelectedSource entry = selection.sources().get(0);
        Assert.assertEquals("c.gor", entry.content());
        Assert.assertArrayEquals(new String[]{"C1", "C2"}, entry.tags());
        Assert.assertEquals("chr1", entry.startChr());
        Assert.assertEquals(0, entry.startPos());
        Assert.assertEquals("chr2", entry.stopChr());
        Assert.assertEquals(100, entry.stopPos());
    }

    @Test
    public void gordWithNothingSelectedHoldsFirstActiveEntryForTheHeader() {
        TableSelection selection = TableSelection.ofGord(new GorDictionaryTable(gord, fileReader), Set.of("NoSuchTag"), true, true);

        Assert.assertEquals(1, selection.sources().size());
        Assert.assertEquals("a.gor", selection.sources().get(0).content());
        Assert.assertTrue(selection.nothingSelected(Set.of("NoSuchTag")));
        Assert.assertFalse(selection.nothingSelected(null));
    }

    @Test(expected = GorDataException.class)
    public void gordUnknownTagFailsWhenNotSilent() {
        TableSelection.ofGord(new GorDictionaryTable(gord, fileReader), Set.of("NoSuchTag"), true, false);
    }

    @Test
    public void nordSelectsEntriesAndTakesSourceColumnFromPropertyOnly() {
        TableSelection selection = TableSelection.ofNord(new NorDictionaryTable(nord, fileReader), Set.of("B"), false);

        Assert.assertEquals(1, selection.sources().size());
        Assert.assertEquals("b.tsv", selection.sources().get(0).content());
        Assert.assertEquals("B", selection.sources().get(0).alias());
        Assert.assertFalse(selection.lineFilter());
        // Not the header line's column name.
        Assert.assertEquals("Source", selection.sourceColumn());
        Assert.assertTrue(selection.validateFiles());
    }

    @Test
    public void nordWithNothingSelectedHasNoSources() {
        TableSelection selection = TableSelection.ofNord(new NorDictionaryTable(nord, fileReader), Set.of("NoSuchTag"), true);

        Assert.assertTrue(selection.sources().isEmpty());
    }
}
