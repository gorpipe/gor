package org.gorpipe.gornew;

import org.gorpipe.gornew.api.RowModels;
import org.gorpipe.gornew.execution.SimpleContext;
import org.gorpipe.gornew.execution.StdoutSink;
import org.gorpipe.gornew.flow.ColumnFlowAnalyzer;
import org.gorpipe.gornew.flow.PlanFlow;
import org.gorpipe.gornew.flow.RowEffect;
import org.gorpipe.gornew.flow.StepFlow;
import org.gorpipe.gornew.logical.CsvSel;
import org.gorpipe.gornew.logical.LogicalPlan;
import org.gorpipe.gornew.parser.QueryParser;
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
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * CSVSEL runs natively, in every row model and wherever batches end, as old gorpipe's
 * CsvSelAnalysis answers it (compared with old gorpipe itself in NativeVsOldCommandTest): the
 * selected tags' values picked out of their buckets' rows, a position and group at a time.
 */
public class CsvSelTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static final String[] MODELS = {"heap", "arrow", "line"};

    @Test
    public void valuesArePickedOutOfTheirBucketsAPositionAndGroupAtATime() throws IOException {
        Path root = fixture();
        for (String model : MODELS) {
            for (int rows : new int[]{1, 2, 1024}) {
                String where = model + ", " + rows + " rows a batch";
                // T5 is b1's second value, T1 b0's second, T6 b1's third. Without -gc, b1's later
                // row at 100 is the one read, and 150, whose only row is in no selected bucket,
                // gives unknowns.
                assertEquals(where, "Chrom\tPos\tvalues\n" + "chr1\t100\t111\n" + "chr1\t150\t333\n"
                                + "chr1\t200\t323\n",
                        run(root, model, rows, "gor hor.gor | csvsel -vs 1 buckets.tsv select.tsv"));
                assertEquals(where, "Chrom\tPos\tRef\tAlt\tvalues\n" + "chr1\t100\tA\tC\t211\n"
                                + "chr1\t100\tA\tG\t131\n" + "chr1\t200\tG\tT\t323\n",
                        run(root, model, rows, "gor hor.gor | csvsel -gc Ref,Alt -vs 1 buckets.tsv select.tsv"));
                // A value two characters long; the unknown is -u's text then old gorpipe's digits.
                assertEquals(where, "Chrom\tPos\tAlt\tvalues\n" + "chr1\t100\tC\t102332\n"
                                + "chr1\t100\tG\t117222\n" + "chr1\t200\tT\t722272\n",
                        run(root, model, rows, "gor hor.gor | csvsel -gc Alt -vs 2 -u 7 buckets.tsv select.tsv"));
                // A row a tag, with -hide leaving out the values it names but not the unknowns.
                assertEquals(where, "Chrom\tPos\tRef\tPN\tvalue\n" + "chr1\t100\tA\tT5\t2\n"
                                + "chr1\t200\tG\tT5\t3\n" + "chr1\t200\tG\tT1\t2\n" + "chr1\t200\tG\tT6\t3\n",
                        run(root, model, rows, "gor hor.gor | where Alt = 'C' or Pos = 200 "
                                + "| csvsel -gc Ref -vs 1 -tag PN -hide 1 buckets.tsv select.tsv"));
                // Values split by a separator, an empty one kept.
                assertEquals(where, "Chrom\tPos\tvalues\n" + "chr1\t100\t2;1;1\n" + "chr1\t200\t3;;3\n",
                        run(root, model, rows, "gor hors.gor | csvsel -s ';' buckets.tsv select.tsv"));
            }
        }
    }

    @Test
    public void itReadsOnlyTheGroupBucketAndValuesColumns() throws IOException {
        Path root = fixture();
        try (SimpleContext ctx = new SimpleContext(root, 1, "csvsel")) {
            LogicalPlan plan = new QueryParser(ctx).parse("gor hor.gor | csvsel -gc Ref -vs 1 buckets.tsv select.tsv");
            assertTrue(plan.toString(), plan instanceof CsvSel);
            PlanFlow flow = ColumnFlowAnalyzer.analyze(plan);
            StepFlow f = flow.of(plan);
            assertEquals(List.of("Chrom", "Pos", "Ref", "bucket", "values"), f.inputs().get(0).used());
            assertEquals(RowEffect.AGGREGATED, f.rows());
        }
    }

    @Test
    public void formsOldGorpipeAnswersOtherwiseRunOnOldGorpipe() throws IOException {
        Path root = fixture();
        assertTrue(explain(root, "gor hor.gor | csvsel -vs 1 buckets.tsv select.tsv").contains("CsvSel("));
        // Old gorpipe is on the tests' classpath: each is planned as old gorpipe's CSVSEL.
        for (String q : List.of("gor hor.gor | csvsel -vs 1 -vcf buckets.tsv select.tsv",
                "gor hor.gor | csvsel -gc Pos -vs 1 buckets.tsv select.tsv",
                "gor hor.gor | csvsel -vs 1 -tag chrom buckets.tsv select.tsv",
                "gor hor.gor | csvsel -vs 1 twice.tsv select.tsv",
                "nor hor.gor | csvsel -vs 1 buckets.tsv select.tsv")) {
            String explained = explain(root, q);
            assertTrue(q + "\n" + explained, explained.contains("OldCommand(csvsel"));
            assertFalse(q + "\n" + explained, explained.contains("CsvSel("));
        }
        // ... and these old gorpipe refuses, with its own message.
        String[][] refused = {
                {"gor hor.gor | csvsel -vs 1 buckets.tsv unknown.tsv", "Unknown pn T9"},
                {"gor hor.gor | csvsel -vs 1 -s , buckets.tsv select.tsv", "but not both"},
                {"gor hor.gor | csvsel -vs 1 notab.tsv select.tsv", "out of bounds"}};
        for (String[] r : refused) {
            try {
                fail(r[0] + " was planned:\n" + explain(root, r[0]));
            } catch (RuntimeException e) {
                assertTrue(r[0] + ": " + e.getMessage(), String.valueOf(e.getMessage()).contains(r[1]));
            }
        }
    }

    @Test
    public void theRowsBeforeAValueTooShortGoOnBeforeTheFailure() throws IOException {
        Path root = fixture();
        Files.writeString(root.resolve("short.gor"), "#Chrom\tPos\tRef\tbucket\tvalues\n"
                + "chr1\t100\tA\tb0\t0123\n" + "chr1\t100\tA\tb1\t3210\n" + "chr1\t100\tC\tb1\t3\n"
                + "chr1\t200\tA\tb1\t1111\n");
        for (String model : MODELS) {
            for (int rows : new int[]{1, 1024}) {
                String where = model + ", " + rows + " rows a batch";
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                try {
                    run(root, model, rows, "gor short.gor | csvsel -gc Ref -vs 1 buckets.tsv select.tsv", bytes);
                    fail(where + ": no failure");
                } catch (RuntimeException e) {
                    assertTrue(where + ": " + e.getMessage(), e.getMessage().contains("Missing values"));
                }
                assertEquals(where, "Chrom\tPos\tRef\tvalues\n" + "chr1\t100\tA\t211\n",
                        bytes.toString(StandardCharsets.UTF_8));
                assertEquals(where, "Chrom\tPos\tRef\tvalues\n" + "chr1\t100\tA\t211\n",
                        run(root, model, rows, "gor short.gor | csvsel -gc Ref -vs 1 buckets.tsv select.tsv | top 1"));
            }
        }
    }

    private static String explain(Path root, String q) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (SimpleContext ctx = new SimpleContext(root, 1, "csvsel");
             PrintStream out = new PrintStream(bytes, true, StandardCharsets.UTF_8)) {
            new ScriptExecutor(ctx).explain(q, out);
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }

    private Path fixture() throws IOException {
        Path root = tmp.getRoot().toPath();
        Files.writeString(root.resolve("hor.gor"), "#Chrom\tPos\tRef\tAlt\tbucket\tExtra\tvalues\n"
                + "chr1\t100\tA\tC\tb0\tx\t012301\n" + "chr1\t100\tA\tC\tb1\tx\t321032\n"
                + "chr1\t100\tA\tG\tb1\tx\t111122\n" + "chr1\t150\tA\tC\tbX\tx\t999999\n"
                + "chr1\t200\tG\tT\tb0\tx\t222233\n");
        Files.writeString(root.resolve("hors.gor"), "#Chrom\tPos\tbucket\tvalues\n"
                + "chr1\t100\tb0\t0;1;22;3\n" + "chr1\t100\tb1\t3;2;1;0\n" + "chr1\t200\tb0\t1;;1;1\n");
        StringBuilder buckets = new StringBuilder("#PN\tbucket\n");
        for (int t = 0; t < 8; t++) buckets.append('T').append(t).append("\tb").append(t / 4).append('\n');
        Files.writeString(root.resolve("buckets.tsv"), buckets.toString());
        Files.writeString(root.resolve("select.tsv"), "#PN\nT5\nT1\nT6\n");
        Files.writeString(root.resolve("unknown.tsv"), "#PN\nT5\nT9\n");
        Files.writeString(root.resolve("twice.tsv"), "#PN\tbucket\nT1\tb0\nT5\tb1\nT1\tb1\nT6\tb1\n");
        Files.writeString(root.resolve("notab.tsv"), "#PN\tbucket\nT1\nT5\tb1\nT6\tb1\n");
        return root;
    }

    private static String run(Path root, String model, int batchRows, String q) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        run(root, model, batchRows, q, bytes);
        return bytes.toString(StandardCharsets.UTF_8);
    }

    private static void run(Path root, String model, int batchRows, String q, ByteArrayOutputStream bytes) {
        try (SimpleContext ctx = new SimpleContext(root, 1, "csvsel")) {
            ctx.setRowModel(RowModels.require(model));
            if (batchRows > 0) ctx.setBatchSize(batchRows);
            new ScriptExecutor(ctx).run(q, new StdoutSink(new PrintStream(bytes, true, StandardCharsets.UTF_8)));
        }
    }
}
