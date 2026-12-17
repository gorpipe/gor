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
 * A windowed sort writes a number read from text as the text it was read as, and breaks a tie on
 * that text, as old gorpipe does: "0.3010" stays "0.3010", and sorts after "0.301". Expected
 * outputs are old gorpipe's.
 */
public class WindowedSortTextTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void numbersKeepTheirSpellingAndTiesOrderOnIt() throws IOException {
        Path root = tmp.getRoot().toPath();
        Files.writeString(root.resolve("in.gor"), "##types:S,I,S,D,I\n#Chrom\tPos\tGene\tScore\tDepth\n"
                + "chr1\t10\tB\t0.3010\t007\n"
                + "chr1\t10\tB\t0.301\t7\n"
                + "chr1\t10\tA\t1.50\t\n"
                + "chr1\t20\tA\t2.0\t3\n"
                + "chr2\t5\tC\t1e3\t+4\n");
        String expected = "Chrom\tPos\tGene\tScore\tDepth\n"
                + "chr1\t10\tA\t1.50\t\n"
                + "chr1\t10\tB\t0.301\t7\n"
                + "chr1\t10\tB\t0.3010\t007\n"
                + "chr1\t20\tA\t2.0\t3\n"
                + "chr2\t5\tC\t1e3\t+4\n";
        // Ordered on the named column only, ties keep their input order.
        String byGene = "Chrom\tPos\tGene\tScore\tDepth\n"
                + "chr1\t10\tA\t1.50\t\n"
                + "chr1\t10\tB\t0.3010\t007\n"
                + "chr1\t10\tB\t0.301\t7\n"
                + "chr1\t20\tA\t2.0\t3\n"
                + "chr2\t5\tC\t1e3\t+4\n";
        for (String model : RowModels.names()) {
            assertEquals(model, expected, run(root, model, "gor in.gor | sort 1000"));
            assertEquals(model, byGene, run(root, model, "gor in.gor | sort chrom -c Gene"));
        }
    }

    private static String run(Path root, String model, String query) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (SimpleContext ctx = new SimpleContext(root, 1, "windowed-sort")) {
            ctx.setRowModel(RowModels.require(model));
            new ScriptExecutor(ctx).run(query,
                    new StdoutSink(new PrintStream(bytes, true, StandardCharsets.UTF_8)));
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }
}
