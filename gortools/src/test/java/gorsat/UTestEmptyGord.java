package gorsat;

import gorsat.process.GorJavaUtilities;
import org.gorpipe.gor.model.DriverBackedFileReader;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * ENGKNOW-4540: empty dictionaries.  A dictionary written with no rows has the columns of its parts (never guessed
 * ones), and an empty dictionary nested in another adds no source to it (as before nested dictionaries were opened on
 * their own).
 */
public class UTestEmptyGord {

    private static final String A_ROWS = "Chrom\tPos\tval\nchr1\t1\ta\nchr2\t1\ta2\n";
    // What older versions wrote for any empty dictionary.
    private static final String DUMMY = "## SERIAL = 0\n## COLUMNS = chrom,pos\n";

    @Rule
    public TemporaryFolder workDir = new TemporaryFolder();
    private Path root;

    @Before
    public void setUp() throws IOException {
        root = workDir.getRoot().toPath();
        write("a.gor", A_ROWS);
        write("nocols.gord", "## SERIAL = 0\n");
        write("zerobytes.gord", "");
        write("dummy.gord", DUMMY);
        // As written when all the parts were empty: the real header, then the guessed one (the last one is read).
        write("twoheaders.gord", "## SERIAL = 0\n## LINE_FILTER = false\n## COLUMNS = Chrom,Pos,val\n" + DUMMY);
        write("realcols.gord", "## COLUMNS = Chrom,Pos,val\n");
        write("othercols.gord", "## COLUMNS = Chrom,Pos,other,more\n");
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

    // ---- Nested reads ----

    @Test
    public void nestedEmptyWithoutColumnsAddsNoSource() throws IOException {
        write("parent.gord", "a.gor\nnocols.gord\n");
        Assert.assertEquals(A_ROWS, run("gor parent.gord"));
        write("parent0.gord", "a.gor\nzerobytes.gord\n");
        Assert.assertEquals(A_ROWS, run("gor parent0.gord"));
    }

    @Test
    public void nestedEmptyWithDummyColumnsAddsNoSource() throws IOException {
        write("parent.gord", "a.gor\ndummy.gord\n");
        Assert.assertEquals(A_ROWS, run("gor parent.gord"));
    }

    @Test
    public void nestedEmptyWithTwoHeadersAddsNoSource() throws IOException {
        write("parent.gord", "a.gor\ntwoheaders.gord\n");
        Assert.assertEquals(A_ROWS, run("gor parent.gord"));
        Assert.assertEquals("Chrom\tPos\tval\tvalx\nchr1\t1\ta\ta\nchr2\t1\ta2\ta2\n",
                run("gor a.gor | join -snpsnp parent.gord | select Chrom,Pos,val,valx"));
    }

    @Test
    public void nestedEmptyFirstInParent() throws IOException {
        write("parent.gord", "dummy.gord\nnocols.gord\na.gor\n");
        Assert.assertEquals(A_ROWS, run("gor parent.gord"));
        Assert.assertEquals("Chrom\tPos\tval\nchr2\t1\ta2\n", run("gor -p chr2 parent.gord"));
    }

    @Test
    public void nestedEmptyWithRealColumnsReads() throws IOException {
        write("parent.gord", "a.gor\nrealcols.gord\n");
        Assert.assertEquals(A_ROWS, run("gor parent.gord"));
    }

    @Test
    public void nestedEmptyWithOtherColumnsIsStillAHeaderMismatch() throws IOException {
        write("parent.gord", "a.gor\nothercols.gord\n");
        String error = error("gor parent.gord");
        Assert.assertTrue(error, error.contains("is different from the first opened file"));

        // Only exactly the columns older versions wrote are taken as unknown.
        write("twocols.gord", "## COLUMNS = Chrom,Pos\n");
        write("parent2.gord", "a.gor\ntwocols.gord\n");
        error = error("gor parent2.gord");
        Assert.assertTrue(error, error.contains("is different from the first opened file"));
    }

    @Test
    public void nestedEmptyWithTagsAndSourceColumn() throws IOException {
        write("parent.gord", "a.gor\tA\ndummy.gord\tB\nnocols.gord\tC\n");
        Assert.assertEquals("Chrom\tPos\tval\tSource\nchr1\t1\ta\tA\nchr2\t1\ta2\tA\n", run("gor -s Source parent.gord"));
        Assert.assertEquals("Chrom\tPos\tval\tSource\nchr1\t1\ta\tA\nchr2\t1\ta2\tA\n", run("gor -f A parent.gord"));
    }

    @Test
    public void threeLevels() throws IOException {
        write("mid.gord", "dummy.gord\nnocols.gord\n");
        write("top.gord", "mid.gord\na.gor\n");
        Assert.assertEquals(A_ROWS, run("gor top.gord"));
    }

    @Test
    public void joinWithEmptyNested() throws IOException {
        // The read that failed: a join against a dictionary whose nested (cache) dictionary is empty.
        write("parent.gord", "a.gor\ndummy.gord\n");
        Assert.assertEquals("Chrom\tPos\tval\tvalx\nchr1\t1\ta\ta\nchr2\t1\ta2\ta2\n",
                run("gor a.gor | join -snpsnp parent.gord | select Chrom,Pos,val,valx"));
    }

    // ---- Only empty entries ----

    @Test
    public void parentWithOnlyEmptyNestedEntries() throws IOException {
        write("parent.gord", "dummy.gord\nnocols.gord\n");
        Assert.assertEquals("chrom\tpos\n", run("gor parent.gord"));
        write("parentcols.gord", "## COLUMNS = Chrom,Pos,val\ndummy.gord\nnocols.gord\n");
        Assert.assertEquals("Chrom\tPos\tval\n", run("gor parentcols.gord"));
        write("parentreal.gord", "dummy.gord\nrealcols.gord\n");
        Assert.assertEquals("Chrom\tPos\tval\n", run("gor parentreal.gord"));
    }

    // ---- Read on its own ----

    @Test
    public void emptyOnItsOwnReadsAsNoRows() throws IOException {
        Assert.assertEquals("chrom\tpos\n", run("gor nocols.gord"));
        Assert.assertEquals("chrom\tpos\n", run("gor dummy.gord"));
        Assert.assertEquals("Chrom\tPos\tval\n", run("gor realcols.gord"));
        // Declared columns are returned as declared.
        write("twocols.gord", "## COLUMNS = Chrom,Pos\n");
        Assert.assertEquals("Chrom\tPos\n", run("gor twocols.gord"));
    }

    @Test
    public void fileWithNoContentOnItsOwnIsAnError() {
        // No write leaves a dictionary without a header: a file cut short is not read as no rows.
        String error = error("gor zerobytes.gord");
        Assert.assertTrue(error, error.matches("Dictionary .*zerobytes.gord has no active lines."));
        error = error("gor a.gor | join -snpsnp zerobytes.gord");
        Assert.assertTrue(error, error.contains("has no active lines."));
    }

    // ---- Writes ----

    private Path dictionaryOf(String folder) {
        return root.resolve(folder).resolve("thedict.gord");
    }

    private static List<String> columnsLines(Path dictionary) throws IOException {
        return Files.readAllLines(dictionary).stream().filter(l -> l.startsWith("##") && l.contains("COLUMNS")).toList();
    }

    @Test
    public void emptyPgorWriteKeepsTheColumnsOfTheQuery() throws IOException {
        run("pgor a.gor | where 2=3 | write out.gord");
        Assert.assertEquals(List.of("## COLUMNS = Chrom,Pos,val"), columnsLines(dictionaryOf("out.gord")));
        Assert.assertEquals(0, Files.readAllLines(dictionaryOf("out.gord")).stream().filter(l -> !l.startsWith("#")).count());
        Assert.assertEquals("Chrom\tPos\tval\n", run("gor out.gord"));

        // Empty parts write no data file (ENGKNOW-3353): one small file has the columns of them all.
        try (var files = Files.list(root.resolve("out.gord"))) {
            Assert.assertEquals(List.of("thecolumns.meta", "thedict.gord"),
                    files.map(p -> p.getFileName().toString()).sorted().toList());
        }

        // Nested with data: reads as the data.
        write("parent.gord", "a.gor\nout.gord\n");
        Assert.assertEquals(A_ROWS, run("gor parent.gord"));
    }

    @Test
    public void emptyWriteHasTheColumnsOfTheSameWriteWithRows() throws IOException {
        write("b.gor", "Chrom\tPos\tval\nchr1\t2\tb\n");
        write("d.gord", "a.gor\tA\nb.gor\tB\n");
        // Each query writes rows as it is, and none with the filter added.
        String[][] queries = {
                {"pgor a.gor | calc x 1 %s| write %s", "Chrom,Pos,val,x"},
                {"pgor <(gor a.gor | calc y 'a|b') %s| write %s", "Chrom,Pos,val,y"},
                {"create #s = gor a.gor | calc z 1; pgor [#s] %s| write %s", "Chrom,Pos,val,z"},
                {"partgor -dict d.gord <(gor d.gord -s PN -f #{tags} %s) | write %s", "Chrom,Pos,val,PN"},
                {"parallel -parts <(norrows 2) <(gor a.gor | calc p #{col:RowNum} %s) | write %s", "Chrom,Pos,val,p"},
        };
        for (int i = 0; i < queries.length; i++) {
            String query = queries[i][0];
            List<String> expected = List.of("## COLUMNS = " + queries[i][1]);
            run(String.format(query, "", "rows" + i + ".gord"));
            Assert.assertEquals(query, expected, columnsLines(dictionaryOf("rows" + i + ".gord")));
            run(String.format(query, "| where 2=3 ", "empty" + i + ".gord"));
            Assert.assertEquals(query, expected, columnsLines(dictionaryOf("empty" + i + ".gord")));
            Assert.assertEquals(query, queries[i][1].replace(',', '\t') + "\n", run("gor empty" + i + ".gord"));
        }
    }

    @Test
    public void emptyForkWriteHasNoGuessedColumns() throws IOException {
        // A fork write puts its files in a folder per fork value: as with rows, the dictionary gets no columns.
        run("pgor a.gor | where 2=3 | write -f val fork.gord");
        Assert.assertEquals(List.of(), columnsLines(dictionaryOf("fork.gord")));
    }

    @Test
    public void emptyWriteWithLinkKeepsTheColumns() throws IOException {
        run("pgor a.gor | where 2=3 | write linked.gord -link thelink.gord");
        Assert.assertEquals(List.of("## COLUMNS = Chrom,Pos,val"), columnsLines(dictionaryOf("linked.gord")));
        Assert.assertEquals("Chrom\tPos\tval\n", run("gor thelink.gord"));

        // The link nested with data: reads as the data.
        write("parent.gord", "a.gor\nthelink.gord.link\n");
        Assert.assertEquals(A_ROWS, run("gor parent.gord"));
    }

    @Test
    public void partlyEmptyWriteReadsAsItsRows() throws IOException {
        // chr2 has no rows: its part writes the columns of the folder, which makes no entry in the dictionary.
        run("pgor a.gor | where Chrom = 'chr1' | write part.gord");
        Assert.assertTrue(Files.exists(root.resolve("part.gord/thecolumns.meta")));
        Assert.assertEquals(List.of("## COLUMNS = Chrom,Pos,val"), columnsLines(dictionaryOf("part.gord")));
        Assert.assertEquals(1, Files.readAllLines(dictionaryOf("part.gord")).stream().filter(l -> !l.startsWith("#")).count());
        Assert.assertEquals("Chrom\tPos\tval\nchr1\t1\ta\n", run("gor part.gord"));
    }

    @Test
    public void dictionaryWithoutPartsHasNoGuessedColumns() throws IOException {
        // Nothing in the folder says what the columns are: none are written.
        Path folder = Files.createDirectory(root.resolve("noparts.gord"));
        Path dictionary = folder.resolve("thedict.gord");
        GorJavaUtilities.writeDictionaryFromMeta("GORDICTFOLDER", new DriverBackedFileReader("", root.toString()),
                folder.toString(), dictionary.toString());
        Assert.assertEquals(List.of(), columnsLines(dictionary));
        Assert.assertEquals("chrom\tpos\n", run("gor noparts.gord"));
    }

    @Test
    public void pgorWriteWithRowsKeepsColumns() throws IOException {
        run("pgor a.gor | write out.gord");
        Assert.assertEquals(List.of("## COLUMNS = Chrom,Pos,val"), columnsLines(dictionaryOf("out.gord")));
        Assert.assertEquals(A_ROWS, run("gor out.gord"));
    }

    @Test
    public void dictionaryFromEmptyPartsHasOneHeaderWithTheirColumns() throws IOException {
        // Parts that were written with no rows (LINE_COUNT = 0): the columns are known.
        Path folder = Files.createDirectory(root.resolve("parts.gord"));
        for (String part : new String[]{"p1", "p2"}) {
            Files.writeString(folder.resolve(part + ".gorz"), "Chrom\tPos\tval\n");
            Files.writeString(folder.resolve(part + ".gorz.meta"),
                    "## SERIAL = 0\n## LINE_COUNT = 0\n## COLUMNS = Chrom,Pos,val\n## MD5 = \n");
        }
        Path dictionary = folder.resolve("thedict.gord");
        GorJavaUtilities.writeDictionaryFromMeta("pgor a.gor | write parts.gord",
                new DriverBackedFileReader("", root.toString()), folder.toString(), dictionary.toString());

        Assert.assertEquals(List.of("## COLUMNS = Chrom,Pos,val"), columnsLines(dictionary));
        Assert.assertEquals(0, Files.readAllLines(dictionary).stream().filter(l -> !l.startsWith("#")).count());
        Assert.assertEquals("Chrom\tPos\tval\n", run("gor parts.gord"));

        write("parent.gord", "a.gor\nparts.gord\n");
        Assert.assertEquals(A_ROWS, run("gor parent.gord"));
    }

    @Test
    public void columnsFileIsNeverAnEntry() throws IOException {
        // Cut short (no LINE_COUNT, no columns): still no part.
        Path folder = Files.createDirectory(root.resolve("cut.gord"));
        Files.writeString(folder.resolve("thecolumns.meta"), "");
        run("gor a.gor | write cut.gord/part1.gorz");
        Path dictionary = folder.resolve("thedict.gord");
        GorJavaUtilities.writeDictionaryFromMeta("GORDICTFOLDER", new DriverBackedFileReader("", root.toString()),
                folder.toString(), dictionary.toString());

        Assert.assertEquals(List.of("## COLUMNS = Chrom,Pos,val"), columnsLines(dictionary));
        Assert.assertEquals(1, Files.readAllLines(dictionary).stream().filter(l -> !l.startsWith("#")).count());
        Assert.assertEquals(A_ROWS, run("gor cut.gord"));

        // And alone in the folder.
        Path alone = Files.createDirectory(root.resolve("cutalone.gord"));
        Files.writeString(alone.resolve("thecolumns.meta"), "");
        GorJavaUtilities.writeDictionaryFromMeta("GORDICTFOLDER", new DriverBackedFileReader("", root.toString()),
                alone.toString(), alone.resolve("thedict.gord").toString());
        Assert.assertEquals(0, Files.readAllLines(alone.resolve("thedict.gord")).stream().filter(l -> !l.startsWith("#")).count());
        Assert.assertEquals("chrom\tpos\n", run("gor cutalone.gord"));
    }

    @Test
    public void columnsOfThePartsWinOverTheColumnsFile() throws IOException {
        // A columns file left by an earlier write to the folder, with other columns.
        Path folder = Files.createDirectory(root.resolve("stale.gord"));
        Files.writeString(folder.resolve("thecolumns.meta"), "## COLUMNS = Chrom,Pos,old\n## LINE_COUNT = 0\n");
        run("gor a.gor | write stale.gord/apart.gorz");
        run("gor a.gor | write stale.gord/zpart.gorz");
        Path dictionary = folder.resolve("thedict.gord");
        GorJavaUtilities.writeDictionaryFromMeta("GORDICTFOLDER", new DriverBackedFileReader("", root.toString()),
                folder.toString(), dictionary.toString());

        Assert.assertEquals(List.of("## COLUMNS = Chrom,Pos,val"), columnsLines(dictionary));
        Assert.assertEquals(2, Files.readAllLines(dictionary).stream().filter(l -> !l.startsWith("#")).count());

        // The same through a pgor write over the folder (it is not cleared).
        Path rewritten = Files.createDirectory(root.resolve("rewritten.gord"));
        Files.writeString(rewritten.resolve("thecolumns.meta"), "## COLUMNS = Chrom,Pos,old\n## LINE_COUNT = 0\n");
        run("pgor a.gor | write rewritten.gord");
        Assert.assertEquals(List.of("## COLUMNS = Chrom,Pos,val"), columnsLines(dictionaryOf("rewritten.gord")));
        Assert.assertEquals(A_ROWS, run("gor rewritten.gord"));
    }
}
