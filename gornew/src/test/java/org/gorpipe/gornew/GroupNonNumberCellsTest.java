package org.gorpipe.gornew;

import org.gorpipe.gornew.api.AsciiDoubles;
import org.gorpipe.gornew.api.RowModels;
import org.gorpipe.gornew.execution.SimpleContext;
import org.gorpipe.gornew.execution.StdoutSink;
import org.gorpipe.gornew.script.ScriptExecutor;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * GROUP's -ic and -fc read each cell as old gorpipe does and pass over one it reads no number
 * from — NA, a list such as 3,4, NaN — where they failed; in every row model, from text, typed
 * text and Arrow files alike.
 */
public class GroupNonNumberCellsTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void cellsWithNoNumberArePassedOver() throws IOException {
        Path root = tmp.newFolder("project").toPath();
        Files.writeString(root.resolve("in.gor"), "#Chrom\tPos\tV\tG\n"
                + "chr1\t1\t5\ta\n" + "chr1\t2\t3,4\ta\n" + "chr1\t3\tNA\tb\n" + "chr1\t4\t 2 \ta\n"
                + "chr1\t5\tnan\tb\n" + "chr1\t6\t1e1\tb\n" + "chr2\t1\tNA\tc\n");
        Files.writeString(root.resolve("typed.gor"), "##types:S,I,D,S\n#Chrom\tPos\tV\tG\n"
                + "chr1\t1\t5\ta\n" + "chr1\t2\tNaN\ta\n" + "chr1\t3\t7\tb\n");
        run(root, "heap", "gor typed.gor | write typed.arrow");
        String sums = "Chrom\tbpStart\tbpStop\tsum_V\n";
        for (String model : new String[]{"heap", "arrow", "line"}) {
            assertEquals(model, "Chrom\tbpStart\tbpStop\tG\tmin_V\tmax_V\tavg_V\tsum_V\n"
                            + "chr1\t0\t250000000\ta\t2\t5\t3.5\t7\n"
                            + "chr1\t0\t250000000\tb\t10\t10\t10.0\t10\n"
                            + "chr2\t0\t250000000\tc\t\t\t\t\n",
                    run(root, model, "gor in.gor | group chrom -gc G -min -max -avg -sum -ic V"));
            for (String file : new String[]{"typed.gor", "typed.arrow"}) {
                assertEquals(model + " " + file, sums + "chr1\t0\t250000000\t12.0\n",
                        run(root, model, "gor " + file + " | group chrom -sum -fc V"));
            }
        }
    }

    @Test
    public void textIsReadAsOldGorpipeReadsIt() {
        assertEquals(2.0, org.gorpipe.gornew.api.CellValues.forAggregate(" 2 "), 0);
        assertEquals(100.0, org.gorpipe.gornew.api.CellValues.forAggregate("1e2"), 0);
        assertEquals(Double.POSITIVE_INFINITY, org.gorpipe.gornew.api.CellValues.forAggregate("info"), 0);
        assertEquals(Double.NEGATIVE_INFINITY, org.gorpipe.gornew.api.CellValues.forAggregate("-Inf"), 0);
        for (String none : new String[]{"", "  ", "NA", "3,4", "x", "nan", "NaNa", null}) {
            assertTrue(String.valueOf(none), Double.isNaN(org.gorpipe.gornew.api.CellValues.forAggregate(none)));
        }
    }

    private static String run(Path root, String model, String q) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (SimpleContext ctx = new SimpleContext(root, 1, "group")) {
            ctx.setRowModel(RowModels.require(model));
            new ScriptExecutor(ctx).run(q, new StdoutSink(new PrintStream(bytes, true, StandardCharsets.UTF_8)));
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }
}
