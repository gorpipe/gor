package org.gorpipe.gor.table.view;

import org.gorpipe.gor.model.DriverBackedFileReader;
import org.gorpipe.gor.model.FileReader;
import org.gorpipe.gor.table.NorDictionaryTable;
import org.gorpipe.gor.table.dictionary.DictionaryTableMeta;
import org.gorpipe.gor.table.dictionary.gor.GorDictionaryTable;
import org.gorpipe.gor.table.provider.SelectedSource;
import org.gorpipe.gor.table.provider.TableClassesTableProvider;
import org.gorpipe.gor.table.provider.TableSelectRequest;
import org.gorpipe.gor.table.provider.TableSelection;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * The view of a table file and the view of a provider's selection of the same table show the readers the same table
 * (ENGKNOW-4448).
 */
public class UTestTableViews {

    @Rule
    public TemporaryFolder workDir = new TemporaryFolder();

    private final TableClassesTableProvider provider = new TableClassesTableProvider();
    private FileReader fileReader;
    private String gord;
    private String nord;

    @Before
    public void setUp() throws Exception {
        Path root = workDir.getRoot().toPath();
        for (String name : new String[]{"a", "b", "c", "bucket"}) {
            Files.writeString(root.resolve(name + ".gor"), "Chrom\tPos\tPN\nchr1\t1\t" + name + "\n");
            Files.writeString(root.resolve(name + ".tsv"), "#Col\n" + name + "\n");
        }
        gord = root.resolve("t.gord").toString();
        Files.writeString(Path.of(gord), "## SOURCE_COLUMN = PN\n"
                + "a.gor|bucket.gor\tA\n"
                + "b.gor|D|bucket.gor\tB\n"
                + "c.gor\tC\tchr1\t0\tchr2\t100\tC1,C2\n");
        nord = root.resolve("t.nord").toString();
        Files.writeString(Path.of(nord), "## LINE_FILTER = false\na.tsv\tA\nb.tsv\tB\n");
        fileReader = new DriverBackedFileReader("", root + "/");
    }

    @Test
    public void gordViewsAreEqual() {
        assertGordViewsEqual(null, true, false);
        assertGordViewsEqual(null, false, false);
        assertGordViewsEqual(Set.of("A"), true, false);
        assertGordViewsEqual(Set.of("A", "C1"), false, false);
        assertGordViewsEqual(Set.of("C2"), true, false);
        assertGordViewsEqual(Set.of(), true, true);
    }

    @Test
    public void gordNothingSelectedHoldsTheFirstActiveEntry() {
        TableView view = TableFileView.gord(new GorDictionaryTable(gord, fileReader), Set.of("NoSuchTag"), true, true);

        Assert.assertTrue(view.nothingSelected());
        Assert.assertEquals(1, view.sources().size());
        Assert.assertEquals("A", view.sources().get(0).alias());
        assertGordViewsEqual(Set.of("NoSuchTag"), true, true);
    }

    @Test
    public void gordSelectionIsNotNothingSelected() {
        TableView view = TableFileView.gord(new GorDictionaryTable(gord, fileReader), Set.of("C1"), true, false);

        Assert.assertFalse(view.nothingSelected());
        Assert.assertEquals("C", view.sources().get(0).alias());
        Assert.assertEquals("chr1", view.sources().get(0).startChr());
        Assert.assertEquals(100, view.sources().get(0).stopPos());
    }

    @Test
    public void nordViewsAreEqual() {
        for (Set<String> tags : Arrays.<Set<String>>asList(null, Set.of("B"))) {
            TableView file = TableFileView.nord(new NorDictionaryTable(nord, fileReader), tags, false);
            TableSelection selection = provider.select(new TableSelectRequest(nord, nord, fileReader, tags, false, false, 1000)).orElseThrow();
            TableView served = new ServedTableView(nord, selection, tags);

            Assert.assertEquals(describe(file), describe(served));
            Assert.assertFalse(file.lineFilter());
            Assert.assertEquals(file.sourceColumn(), served.sourceColumn());
            Assert.assertEquals(file.validateFiles(), served.validateFiles());
        }
    }

    @Test
    public void fileViewSelectsOnFirstUse() {
        TableView view = TableFileView.nord(new NorDictionaryTable(nord, fileReader), Set.of("NoSuchTag"), false);

        // The selection fails when it is read, as for the iterator that reads it.
        Assert.assertThrows(RuntimeException.class, view::sources);
    }

    private void assertGordViewsEqual(Set<String> tags, boolean allowBucketAccess, boolean silentTagFilter) {
        TableView file = TableFileView.gord(new GorDictionaryTable(gord, fileReader), tags, allowBucketAccess, silentTagFilter);
        TableSelection selection = provider.select(
                new TableSelectRequest(gord, gord, fileReader, tags, allowBucketAccess, silentTagFilter, 1000)).orElseThrow();
        TableView served = new ServedTableView(gord, selection, tags);

        String label = "tags " + tags + " buckets " + allowBucketAccess;
        Assert.assertEquals(label, describe(file), describe(served));
        Assert.assertEquals(label, file.nothingSelected(), served.nothingSelected());
        Assert.assertEquals(label, file.allActiveTags(), served.allActiveTags());
        Assert.assertEquals(label, file.getProperty(DictionaryTableMeta.HEADER_SOURCE_COLUMN_KEY),
                served.getProperty(DictionaryTableMeta.HEADER_SOURCE_COLUMN_KEY));
    }

    private static String describe(TableView view) {
        List<String> sources = view.sources().stream().map(UTestTableViews::describe).collect(Collectors.toList());
        return String.join("\n", "root " + view.rootPath(), "columns " + Arrays.toString(view.columns()),
                "lineFilter " + view.lineFilter(), "deleted " + view.hasDeletedEntries(),
                "activeTags " + view.hasActiveTags(), String.join("\n", sources));
    }

    private static String describe(SelectedSource s) {
        return String.join(" ", s.content(), s.alias(), Arrays.toString(s.tags()), s.startChr(), "" + s.startPos(),
                s.stopChr(), "" + s.stopPos(), "" + s.sourceInserted(), "" + s.bucketDeletedTags());
    }
}
