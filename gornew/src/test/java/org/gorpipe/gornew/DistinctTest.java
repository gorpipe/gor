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
import java.util.LinkedHashSet;
import java.util.Random;
import java.util.Set;

import static org.junit.Assert.assertEquals;

/**
 * DISTINCT runs natively, in every row model, as old gorpipe's does: a row is dropped when the
 * same text was already seen at its chromosome and position, and the rows kept stay in input
 * order. NOR input is one position throughout.
 */
public class DistinctTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static final String[] MODELS = {"heap", "arrow", "line"};

    @Test
    public void aRepeatIsDroppedOnlyAtTheSamePosition() throws IOException {
        Path root = tmp.newFolder("project").toPath();
        Files.writeString(root.resolve("in.gor"), "#Chrom\tPos\tG\n"
                + "chr1\t1\ta\n" + "chr1\t1\tb\n" + "chr1\t1\ta\n" + "chr1\t2\ta\n" + "chr1\t2\ta\n"
                + "chr2\t2\ta\n" + "chr2\t3\tb\n");
        for (String model : MODELS) {
            assertEquals(model, "Chrom\tPos\tG\n" + "chr1\t1\ta\n" + "chr1\t1\tb\n" + "chr1\t2\ta\n"
                    + "chr2\t2\ta\n" + "chr2\t3\tb\n", run(root, model, "gor in.gor | distinct"));
            // Rows are compared by all their cells: with G gone, chr1 1 is one row.
            assertEquals(model, "Chrom\tPos\n" + "chr1\t1\n" + "chr1\t2\n" + "chr2\t2\n" + "chr2\t3\n",
                    run(root, model, "gor in.gor | select Chrom,Pos | distinct"));
        }
    }

    @Test
    public void manyRowsAtOnePositionAndNorInputMatchFirstSeenOrder() throws IOException {
        // Enough rows at one position, and in one NOR input, that the rows seen are looked up by
        // hash rather than one by one; the answer is still the first occurrence of each, in order.
        Path root = tmp.newFolder("many").toPath();
        Random rnd = new Random(7);
        StringBuilder gor = new StringBuilder("#Chrom\tPos\tV\n");
        StringBuilder nor = new StringBuilder("#V\tW\n");
        Set<String> gorExpected = new LinkedHashSet<>();
        Set<String> norExpected = new LinkedHashSet<>();
        for (int i = 0; i < 3000; i++) {
            int pos = i < 2000 ? 5 : 6;
            String row = "chr1\t" + pos + "\tv" + rnd.nextInt(300);
            gor.append(row).append('\n');
            gorExpected.add(row);
            String n = "w" + rnd.nextInt(400) + "\tx" + rnd.nextInt(2);
            nor.append(n).append('\n');
            norExpected.add(n);
        }
        Files.writeString(root.resolve("many.gor"), gor);
        Files.writeString(root.resolve("many.tsv"), nor);
        for (String model : MODELS) {
            assertEquals(model, "Chrom\tPos\tV\n" + String.join("\n", gorExpected) + "\n",
                    run(root, model, "gor many.gor | distinct"));
            // The header's '#' is the only thing the sink adds to a NOR header; it is not compared.
            assertEquals(model, "V\tW\n" + String.join("\n", norExpected) + "\n",
                    run(root, model, "nor many.tsv | distinct").replaceFirst("^#", ""));
        }
    }

    private static String run(Path root, String model, String q) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (SimpleContext ctx = new SimpleContext(root, 1, "distinct")) {
            ctx.setRowModel(RowModels.require(model));
            new ScriptExecutor(ctx).run(q, new StdoutSink(new PrintStream(bytes, true, StandardCharsets.UTF_8)));
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }
}
