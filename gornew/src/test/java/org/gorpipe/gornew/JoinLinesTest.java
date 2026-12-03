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
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * A join of rows kept as lines writes each output row as the left line and the right row's rest,
 * as bytes. It answers as the Arrow model does, which keeps no lines and joins a cell at a time:
 * across a cross product, empty cells, a left join, and either side arriving without lines.
 */
public class JoinLinesTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void joiningLinesAnswersAsJoiningCells() throws IOException {
        Path root = tmp.getRoot().toPath();
        StringBuilder a = new StringBuilder("#Chrom\tPos\tGene\tCount\n");
        StringBuilder b = new StringBuilder("#Chrom\tPos\tRef\tScore\tNote\n");
        for (int i = 0; i < 2500; i++) {
            String chrom = i < 1200 ? "chr1" : "chr2";
            int pos = 1 + i / 2;
            a.append(chrom).append('\t').append(pos).append("\tG").append(i % 7).append('\t')
             .append(i % 5 == 0 ? "" : String.valueOf(i % 9)).append('\n');
            // Up to three right rows a position, some positions none: products and misses.
            for (int k = 0; k < i % 4; k++) {
                b.append(chrom).append('\t').append(pos).append('\t').append("ACGT".charAt(k))
                 .append('\t').append(k == 1 ? "" : String.valueOf(i * 0.5 + k)).append('\t')
                 .append(i % 3 == 0 ? "" : "n" + k).append('\n');
            }
        }
        Files.writeString(root.resolve("a.gor"), a.toString());
        Files.writeString(root.resolve("b.gor"), b.toString());

        for (String q : List.of(
                "gor a.gor | join -snpsnp b.gor",
                "gor a.gor | join -snpsnp -l -e missing b.gor",
                "gor a.gor | where Count > 2 | join -snpsnp b.gor",
                "gor a.gor | join -snpsnp <(gor b.gor | where Score > 300)>")) {
            String cells = run(root, "arrow", q);
            assertTrue(q + " produced nothing", cells.split("\n").length > 100);
            assertEquals(q, cells, run(root, "heap", q));
            assertEquals(q, cells, run(root, "line", q));
        }
    }

    private static String run(Path root, String model, String q) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (SimpleContext ctx = new SimpleContext(root, 1, "join-lines")) {
            ctx.setRowModel(RowModels.require(model));
            ctx.setBatchSize(300);
            new ScriptExecutor(ctx).run(q, new StdoutSink(new PrintStream(bytes, true, StandardCharsets.UTF_8)));
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }
}
