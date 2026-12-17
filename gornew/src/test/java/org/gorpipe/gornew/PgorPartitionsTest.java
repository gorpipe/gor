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

/**
 * PGOR over a file gornew reads itself is split by chromosome over gornew's own reader, in every
 * format and row model: each chromosome is a partition of its own, so a stateful step such as TOP
 * applies per chromosome, as old gorpipe's PGOR applies it, and a partition holds only its own
 * chromosome's rows even where the format hands over more than were asked for (an Arrow file read
 * under the Arrow model hands over whole batches).
 */
public class PgorPartitionsTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void eachChromosomeIsAPartitionInEveryFormatAndModel() throws IOException {
        Path root = tmp.newFolder("project").toPath();
        StringBuilder gor = new StringBuilder("#Chrom\tPos\tGene\n");
        for (String chrom : new String[]{"chr1", "chr2", "chr3"}) {
            for (int pos = 1; pos <= 50; pos++) gor.append(chrom).append('\t').append(pos * 10).append("\tG").append(pos % 4).append('\n');
        }
        Files.writeString(root.resolve("in.gor"), gor.toString());
        run(root, "heap", "gor in.gor | write in.arrow");
        run(root, "heap", "gor in.gor | write in.gorz");
        String firstOfEach = "Chrom\tPos\tGene\nchr1\t10\tG1\nchr2\t10\tG1\nchr3\t10\tG1\n";
        String counts = run(root, "heap", "gor in.gor | group chrom -gc Gene -count");
        for (String file : new String[]{"in.gor", "in.gorz", "in.arrow"}) {
            for (String model : new String[]{"heap", "arrow"}) {
                String what = file + " under " + model;
                assertEquals(what, firstOfEach, run(root, model, "pgor " + file + " | top 1"));
                assertEquals(what, counts, run(root, model, "pgor " + file + " | group chrom -gc Gene -count"));
            }
        }
    }

    private static String run(Path root, String model, String q) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (SimpleContext ctx = new SimpleContext(root, 2, "pgor")) {
            ctx.setRowModel(RowModels.require(model));
            new ScriptExecutor(ctx).run(q, new StdoutSink(new PrintStream(bytes, true, StandardCharsets.UTF_8)));
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }
}
