package org.gorpipe.gornew.oldgor;

import org.gorpipe.gor.model.RowBase;
import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.RowModels;
import org.gorpipe.gornew.sources.GorFileDataSource;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;

/**
 * An old command is fed rows made from the lines a batch holds, given the cell ends the batch
 * already knows rather than finding its tabs again. Each such row must be the row old gorpipe
 * makes of the line itself: the same text, the same splits, chromosome and position.
 */
public class RowOfLineTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static final List<String> LINES = List.of(
            "chr1\t100\ta\t1.5\tx",
            "chr1\t200\t\t2\ty",
            "chr1\t300\tGén\t3\tz",          // not ASCII: the row finds its own tabs
            "chr10\t7\tb\t\t",
            "chr2\t0\tlast\t4\tw");

    @Test
    public void aRowMadeFromALineIsTheRowOldGorpipeMakesOfIt() throws Exception {
        Path file = tmp.getRoot().toPath().resolve("in.gor");
        Files.writeString(file, "#Chrom\tPos\tA\tB\tC\n" + String.join("\n", LINES) + "\n",
                StandardCharsets.UTF_8);
        GorFileDataSource source = new GorFileDataSource(file);
        for (String model : RowModels.names()) {
            RowBytes cache = new RowBytes();
            int line = 0;
            String chr1 = null;
            try (CloseableBatchIterator it = source.partitions().get(0)
                    .scan(List.of(), RowModels.require(model))) {
                while (it.hasNext()) {
                    try (RecordBatch b = it.next()) {
                        for (int r = 0; r < b.rowCount(); r++, line++) {
                            RowBase made = OldAnalysisAdapter.rowOf(b, r, 5, cache);
                            assertNotNull(model, made);
                            RowBase old = new RowBase(LINES.get(line));
                            String at = model + " line " + line;
                            assertEquals(at, old.getAllCols().toString(), made.getAllCols().toString());
                            assertArrayEquals(at + " " + Arrays.toString(made.getSplitArray()),
                                    old.getSplitArray(), made.getSplitArray());
                            assertEquals(at, old.chr, made.chr);
                            assertEquals(at, old.pos, made.pos);
                            assertEquals(at, old.numCols(), made.numCols());
                            if (line == 0) chr1 = made.chr;
                            // The ASCII rows of one chromosome share its name.
                            if (line == 1) assertSame(at, chr1, made.chr);
                        }
                    }
                }
            }
            assertEquals(model, LINES.size(), line);
        }
    }

    /**
     * A row written out cell by cell — a batch with no line in the command's order — finds its
     * tabs in one pass over its bytes. It is still the row old gorpipe makes of the text, including
     * where the tabs are not one per column: a cell holding a tab, or too few cells.
     */
    @Test
    public void aRowMadeFromBytesIsTheRowOldGorpipeMakesOfIt() {
        String[][] cases = {
                {"5", "chr1\t100\ta\t1.5\tx"},
                {"5", "chr1\t200\t\t2\t"},
                {"5", "chr1\t300\tGén\t3\tz"},      // not ASCII
                {"5", "chr1\t400\ta\tb\tc\td"},     // a cell holding a tab: one column more
                {"5", "chr1\t500\ta\tb"},           // one column fewer
                {"4", "chrN\t0\tx\ty"},             // a NOR row behind its placeholders
        };
        RowBytes cache = new RowBytes();
        for (String[] c : cases) {
            int width = Integer.parseInt(c[0]);
            String text = c[1];
            byte[] bytes = ("pre" + text + "post").getBytes(StandardCharsets.UTF_8);
            int to = bytes.length - 4;
            RowBase made = OldAnalysisAdapter.rowOfLine(bytes, 3, to, width, cache);
            RowBase old = new RowBase(text);
            assertEquals(text, old.getAllCols().toString(), made.getAllCols().toString());
            assertArrayEquals(text + " " + Arrays.toString(made.getSplitArray()),
                    old.getSplitArray(), made.getSplitArray());
            assertEquals(text, old.chr, made.chr);
            assertEquals(text, old.numCols(), made.numCols());
            assertEquals(text, old.pos, made.pos);
        }
    }
}
