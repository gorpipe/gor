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
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;

/**
 * The line and heap models take a row into a batch, copy it on, and write it out as a whole line
 * where they can — and a cell at a time where they cannot. Every query here answers the same
 * under both as under the Arrow model, which has no such paths, whatever the rows look like.
 */
public class LineRowFastPathTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void wholeLinesAnswerAsCellsDo() throws IOException {
        Path root = tmp.getRoot().toPath();
        Files.writeString(root.resolve("odd.gor"), "#Chrom\tPos\tA\tB\n"
                + "chr1\t10\tx\ty\n"
                // a trailing empty cell
                + "chr1\t20\tx\t\n"
                // too few cells
                + "chr1\t30\tx\n"
                // too many cells
                + "chr1\t40\tx\ty\textra\n"
                // all empty after the position
                + "chr1\t50\t\t\n"
                + "chr2\t5\tz\tw\n");
        Files.writeString(root.resolve("two.gor"), "#Chrom\tPos\nchr1\t10\nchr1\t20\nchr2\t1\n");
        run(root, "heap", "gor odd.gor | write odd.gorz", 1024);
        List<String> queries = List.of("gor odd.gor", "gor odd.gorz", "gor two.gor",
                "gor odd.gor | where A = 'x'", "gor odd.gor | merge odd.gor",
                "gor odd.gorz | merge odd.gor", "gor two.gor | merge two.gor",
                "gor odd.gor | select Chrom,Pos,B", "gor odd.gor | top 3");
        List<String> differences = new ArrayList<>();
        for (String q : queries) {
            for (int size : new int[]{1, 2, 1024}) {
                // Arrow writes and copies a cell at a time: the reference.
                String cells = run(root, "arrow", q, size);
                for (String model : List.of("line", "heap")) {
                    String lines = run(root, model, q, size);
                    if (!cells.equals(lines)) {
                        differences.add(q + " [" + model + "] at " + size + ":\n" + cells + "vs\n" + lines);
                    }
                }
            }
        }
        assertEquals(String.join("\n", differences), 0, differences.size());
    }

    private static String run(Path root, String model, String q, int size) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (SimpleContext ctx = new SimpleContext(root, 1, "fast")) {
            ctx.setRowModel(RowModels.require(model));
            ctx.setBatchSize(size);
            StdoutSink sink = new StdoutSink(new PrintStream(bytes, true, StandardCharsets.UTF_8))
                    .withRenderKernel(ctx.rowModel().kernel(org.gorpipe.gornew.api.kernels.RenderKernel.class)
                            .orElseGet(org.gorpipe.gornew.api.kernels.Kernels::genericRender));
            new ScriptExecutor(ctx).run(q, sink);
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }
}
