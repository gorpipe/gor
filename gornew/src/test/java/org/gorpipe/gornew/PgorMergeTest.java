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

/**
 * Under PGOR, a MERGE brings in its other source for the partition's chromosome only.
 *
 * Each partition merged in the whole of the other file, so {@code pgor a.gor | merge b.gor} gave
 * every row of b.gor once per partition: 2,600,001 lines where old gorpipe gives 200,001. PGOR
 * splits a query by chromosome and joins the parts in order, so its answer is the plain query's.
 *
 * The parts were joined chr1, chr2, ..., chr10, where a GOR file and old gorpipe's PGOR hold them
 * in the text order of their names, chr1, chr10, chr2: chr10's rows came out after chr9's.
 */
public class PgorMergeTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void pgorGivesThePlainQuerysRowsInTheirOrder() throws IOException {
        Path root = tmp.getRoot().toPath();
        write(root.resolve("a.gor"), List.of("chr1", "chr10", "chr2", "chrX"), 0);
        write(root.resolve("b.gor"), List.of("chr1", "chr10", "chr3", "chrY"), 1);
        for (String model : RowModels.names()) {
            for (String tail : List.of("select Chrom,Pos", "merge b.gor", "merge <(gor b.gor | where Pos > 20)",
                    "merge -s b.gor", "where Pos < 30 | merge b.gor | where Pos > 5")) {
                assertEquals(model + " " + tail, run(root, model, "gor a.gor | " + tail),
                        run(root, model, "pgor a.gor | " + tail));
            }
        }
    }

    private static void write(Path file, List<String> chroms, int offset) throws IOException {
        StringBuilder text = new StringBuilder("#Chrom\tPos\tV\n");
        for (String chrom : chroms) {
            for (int pos = 1 + offset; pos <= 40; pos += 3) {
                text.append(chrom).append('\t').append(pos).append('\t').append(file.getFileName())
                        .append('\n');
            }
        }
        Files.writeString(file, text);
    }

    private static String run(Path root, String model, String q) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (SimpleContext ctx = new SimpleContext(root, 4, "pgor-merge")) {
            ctx.setRowModel(RowModels.require(model));
            new ScriptExecutor(ctx).run(q, new StdoutSink(new PrintStream(bytes, true, StandardCharsets.UTF_8)));
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }
}
