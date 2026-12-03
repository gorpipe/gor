package org.gorpipe.gornew;

import org.gorpipe.gornew.api.Batches;
import org.gorpipe.gornew.api.RowModels;
import org.gorpipe.gornew.execution.SimpleContext;
import org.gorpipe.gornew.execution.StdoutSink;
import org.gorpipe.gornew.script.ScriptExecutor;
import org.junit.After;
import org.junit.Before;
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

/**
 * A merge's output is the same however the rows fall into batches: long stretches taken from one
 * input, rows alternating between the two, empty cells inside a stretch, and stretches that
 * straddle the end of an input or output batch. Every model, batch sizes down to one row, text
 * input and a typed Arrow file.
 */
public class MergeBatchBoundaryTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private Path root;
    private final int defaultRows = Batches.rows();

    @Before
    public void writeFixture() throws IOException {
        root = tmp.getRoot().toPath();
        String header = "##types:S,I,S,I,D\n#Chrom\tPos\tGene\tCount\tScore\n";
        StringBuilder a = new StringBuilder(header);
        StringBuilder b = new StringBuilder(header);
        for (int i = 0; i < 600; i++) {
            // A long stretch of a's own, then rows alternating, then a stretch of b's own.
            int pos = 1000 + i * 3;
            String row = "\t" + pos + "\t" + (i % 9 == 0 ? "" : "G" + (i % 13)) + "\t"
                    + (i % 7 == 0 ? "" : Integer.toString(i * 11 % 500)) + "\t"
                    + (i % 11 == 0 ? "" : Double.toString(i / 16.0)) + "\n";
            if (i < 250 || (i < 400 && i % 2 == 0)) a.append("chr1").append(row);
            if (i >= 400 || (i >= 250 && i % 2 == 1) || i % 50 == 0) b.append("chr1").append(row);
        }
        for (int i = 0; i < 100; i++) a.append("chr2\t").append(10 + i).append("\tT\t").append(i).append("\t0.5\n");
        Files.writeString(root.resolve("a.gor"), a.toString());
        Files.writeString(root.resolve("b.gor"), b.toString());
        run("heap", "gor a.gor | write a.arrow");
        run("heap", "gor b.gor | write b.arrow");
    }

    @After
    public void restoreBatchSize() {
        Batches.setRows(defaultRows);
    }

    @Test
    public void everyBatchSizeAndModelGivesTheSameMerge() {
        for (String query : List.of("gor %s | merge %s", "gor %s | where Count > 100 | merge %s")) {
            Batches.setRows(1024);
            String reference = run("line", String.format(query, "a.gor", "b.gor"));
            for (int rows : List.of(1, 2, 5, 64, 1024)) {
                Batches.setRows(rows);
                for (String model : RowModels.names()) {
                    for (String ext : List.of("gor", "arrow")) {
                        String q = String.format(query, "a." + ext, "b." + ext);
                        assertEquals(model + ", " + rows + " rows a batch: " + q, reference, run(model, q));
                    }
                }
            }
        }
    }

    private String run(String model, String query) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (SimpleContext ctx = new SimpleContext(root, 1, "merge-batches")) {
            ctx.setRowModel(RowModels.require(model));
            new ScriptExecutor(ctx).run(query,
                    new StdoutSink(new PrintStream(bytes, true, StandardCharsets.UTF_8)));
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }
}
