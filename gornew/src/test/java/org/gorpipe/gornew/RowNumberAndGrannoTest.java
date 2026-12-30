package org.gorpipe.gornew;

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
 * ROWNUM and GRANNO run natively, in every row model, answering as old gorpipe's do: ROWNUM
 * counts the rows, or each group's; GRANNO adds its group's aggregates to every row of a bin,
 * rendered as old gorpipe's GRANNO renders them rather than as GROUP does.
 */
public class RowNumberAndGrannoTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static final String[] MODELS = {"heap", "arrow", "line"};

    private Path data() throws IOException {
        Path root = tmp.newFolder("project").toPath();
        Files.writeString(root.resolve("in.gor"), "#Chrom\tPos\tG\tV\n"
                + "chr1\t1\ta\t4\n" + "chr1\t2\tb\tNA\n" + "chr1\t3\ta\t2\n" + "chr1\t12\ta\t5\n"
                + "chr2\t1\tb\t1.5\n");
        return root;
    }

    @Test
    public void rowsAreNumberedInOrderAndByGroup() throws IOException {
        Path root = data();
        for (String model : MODELS) {
            assertEquals(model, "Chrom\tPos\tG\tV\trownum\n" + "chr1\t1\ta\t4\t1\n" + "chr1\t2\tb\tNA\t1\n"
                            + "chr1\t3\ta\t2\t2\n" + "chr1\t12\ta\t5\t3\n" + "chr2\t1\tb\t1.5\t2\n",
                    run(root, model, "gor in.gor | rownum -gc G"));
            assertEquals(model, "5\n", run(root, model, "gor in.gor | rownum | where rownum = 5 | select rownum")
                    .split("\n", 2)[1]);
        }
    }

    @Test
    public void everyRowGetsItsGroupsAggregatesForItsBin() throws IOException {
        Path root = data();
        for (String model : MODELS) {
            // Bins of 10: chr1 1-10, chr1 11-20, chr2 1-10. NA is no number and passed over; a
            // median is the middle value, not averaged; -lis lists values read, so 4 not 4.0 for -ic.
            assertEquals(model, "Chrom\tPos\tG\tV\tallCount\tmed_V\tlis_V\tsum_V\n"
                            + "chr1\t1\ta\t4\t2\t4\t4,2\t6\n" + "chr1\t2\tb\tNA\t1\t\t\t\n"
                            + "chr1\t3\ta\t2\t2\t4\t4,2\t6\n" + "chr1\t12\ta\t5\t1\t5\t5\t5\n"
                            + "chr2\t1\tb\t1.5\t1\t1\t1\t1\n",
                    run(root, model, "gor in.gor | granno 10 -gc G -count -med -lis -sum -ic V"));
            assertEquals(model, "Chrom\tPos\tG\tV\tlis_V\tstd_V\n"
                            + "chr1\t1\ta\t4\t4.0,2.0,5.0\t1.2472191289246477\n"
                            + "chr1\t2\tb\tNA\t\t\n"
                            + "chr1\t3\ta\t2\t4.0,2.0,5.0\t1.2472191289246477\n"
                            + "chr1\t12\ta\t5\t4.0,2.0,5.0\t1.2472191289246477\n"
                            + "chr2\t1\tb\t1.5\t1.5\t0.0\n",
                    run(root, model, "gor in.gor | granno chrom -gc G -lis -std -fc V"));
            // -set and -lis keep values only while they fit in -len characters.
            assertTrue(model, run(root, model, "gor in.gor | granno genome -lis -sc V -len 10")
                    .contains("\t4,NA,2,5\n"));
        }
    }

    private static String run(Path root, String model, String q) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (SimpleContext ctx = new SimpleContext(root, 1, "rownum")) {
            ctx.setRowModel(RowModels.require(model));
            new ScriptExecutor(ctx).run(q, new StdoutSink(new PrintStream(bytes, true, StandardCharsets.UTF_8)));
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }
}
