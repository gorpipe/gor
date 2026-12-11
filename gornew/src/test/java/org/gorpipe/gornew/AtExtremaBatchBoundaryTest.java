package org.gorpipe.gornew;

import org.gorpipe.gornew.api.Batches;
import org.gorpipe.gornew.api.RowModels;
import org.gorpipe.gornew.execution.SimpleContext;
import org.gorpipe.gornew.execution.StdoutSink;
import org.gorpipe.gornew.script.ScriptExecutor;
import org.junit.After;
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
 * ATMAX and ATMIN write each bin's extreme row from where it lies, its batch held open until it
 * is written — however the input batches fall across a bin and the output batches across the
 * bins. The expected rows are worked out here, by brute force.
 */
public class AtExtremaBatchBoundaryTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private final int defaultRows = Batches.rows();

    @After
    public void restoreBatchSize() {
        Batches.setRows(defaultRows);
    }

    @Test
    public void eachBinsExtremeRowIsWrittenWhateverTheBatchSize() throws IOException {
        Path root = tmp.getRoot().toPath();
        int rows = 90;
        String[] chrom = new String[rows];
        int[] pos = new int[rows];
        Double[] score = new Double[rows];
        StringBuilder in = new StringBuilder("##types:S,I,S,D\n#Chrom\tPos\tName\tScore\n");
        String[] lines = new String[rows];
        for (int i = 0; i < rows; i++) {
            chrom[i] = i < 70 ? "chr1" : "chr2";
            // Bins of 100: some hold one row, some many, some start on an empty cell.
            pos[i] = 1 + (i < 70 ? i * i / 3 : (i - 70) * 40);
            score[i] = i % 9 == 4 ? null : (double) ((i * 37) % 23);
            lines[i] = chrom[i] + '\t' + pos[i] + '\t' + (i % 5 == 0 ? "" : "n" + i) + '\t'
                    + (score[i] == null ? "" : score[i] + (i % 2 == 0 ? "0" : ""));
            in.append(lines[i]).append('\n');
        }
        Files.writeString(root.resolve("in.gor"), in.toString());

        for (boolean max : List.of(true, false)) {
            StringBuilder expected = new StringBuilder("Chrom\tPos\tName\tScore\n");
            int best = -1;
            for (int i = 0; i <= rows; i++) {
                boolean newBin = i == rows || best < 0 || !chrom[i].equals(chrom[best])
                        || (pos[i] - 1) / 100 != (pos[best] - 1) / 100;
                if (newBin) {
                    if (best >= 0) expected.append(lines[best]).append('\n');
                    best = i;
                    continue;
                }
                // The first row holds until a later one is strictly better; an empty cell is
                // never better and nothing beats it.
                double b = score[best] == null ? Double.NaN : score[best];
                double v = score[i] == null ? Double.NaN : score[i];
                if (max ? v > b : v < b) best = i;
            }
            String query = "gor in.gor | " + (max ? "atmax" : "atmin") + " 100 Score";
            for (int batch : List.of(1, 2, 3, 7, 1024)) {
                Batches.setRows(batch);
                for (String model : RowModels.names()) {
                    assertEquals(model + ", " + batch + " rows a batch: " + query,
                            expected.toString(), run(root, model, query));
                }
            }
        }
    }

    private static String run(Path root, String model, String query) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (SimpleContext ctx = new SimpleContext(root, 1, "atextrema-batches")) {
            ctx.setRowModel(RowModels.require(model));
            new ScriptExecutor(ctx).run(query,
                    new StdoutSink(new PrintStream(bytes, true, StandardCharsets.UTF_8)));
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }
}
