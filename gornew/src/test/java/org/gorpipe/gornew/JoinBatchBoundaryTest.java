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
 * A join's output is the same however the rows fall into batches: whether a left row's pairs, or
 * a stretch of left rows, straddle the end of an input or output batch, and whether rows a
 * LEFTJOIN keeps without a match come between them. Every model, batch sizes down to one row,
 * text input and a typed Arrow file, with empty cells.
 */
public class JoinBatchBoundaryTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private Path root;
    private final int defaultRows = Batches.rows();

    @Before
    public void writeFixture() throws IOException {
        root = tmp.getRoot().toPath();
        StringBuilder left = new StringBuilder("##types:S,I,S,D\n#Chrom\tPos\tGene\tScore\n");
        StringBuilder right = new StringBuilder("##types:S,I,S,I\n#Chrom\tPos\tAllele\tDepth\n");
        for (int i = 0; i < 400; i++) {
            int pos = 100 + i * 2;
            left.append("chr1\t").append(pos).append('\t').append(i % 6 == 0 ? "" : "G" + i)
                    .append('\t').append(i % 10 == 0 ? "" : Double.toString(i / 4.0)).append('\n');
            if (i % 5 == 0) left.append("chr1\t").append(pos).append("\tDUP").append(i).append("\t1.5\n");
            // Some left positions have no right row, some one, some several.
            int copies = i % 4;
            for (int k = 0; k < copies; k++) {
                right.append("chr1\t").append(pos).append('\t').append("ACGT".charAt(k))
                        .append('\t').append(k == 2 ? "" : Integer.toString(i * 10 + k)).append('\n');
            }
        }
        Files.writeString(root.resolve("left.gor"), left.toString());
        Files.writeString(root.resolve("right.gor"), right.toString());
        run("heap", "gor left.gor | write left.arrow");
        run("heap", "gor right.gor | write right.arrow");
    }

    @After
    public void restoreBatchSize() {
        Batches.setRows(defaultRows);
    }

    @Test
    public void everyBatchSizeAndModelGivesTheSameJoin() {
        for (String query : List.of("gor %s | join -snpsnp %s", "gor %s | leftjoin -snpsnp %s",
                "gor %s | join -snpsnp %s | where Depth > 50")) {
            Batches.setRows(1024);
            String reference = run("line", String.format(query, "left.gor", "right.gor"));
            for (int rows : List.of(1, 2, 3, 7, 64, 1024)) {
                Batches.setRows(rows);
                for (String model : RowModels.names()) {
                    for (String ext : List.of("gor", "arrow")) {
                        String q = String.format(query, "left." + ext, "right." + ext);
                        assertEquals(model + ", " + rows + " rows a batch: " + q, reference, run(model, q));
                    }
                }
            }
        }
    }

    private String run(String model, String query) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (SimpleContext ctx = new SimpleContext(root, 1, "join-batches")) {
            ctx.setRowModel(RowModels.require(model));
            new ScriptExecutor(ctx).run(query,
                    new StdoutSink(new PrintStream(bytes, true, StandardCharsets.UTF_8)));
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }
}
