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
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;

/**
 * A left row's matches are written from the left row where it lies, its batch held open until
 * the last of them is written — however the left batches, the right batches and the output
 * batches fall across those matches. The variants are all single-base substitutions, so the
 * expected rows can be worked out here by brute force: a left variant joins the right rows at
 * its chromosome and position with its Alt, in the right side's order.
 */
public class VarJoinBatchBoundaryTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private final int defaultRows = Batches.rows();

    @After
    public void restoreBatchSize() {
        Batches.setRows(defaultRows);
    }

    @Test
    public void everyMatchOfEveryLeftRowIsWrittenWhateverTheBatchSize() throws IOException {
        Path root = tmp.getRoot().toPath();
        StringBuilder left = new StringBuilder("##types:S,I,S,S,S,D,I\n#Chrom\tPos\tRef\tAlt\tName\tScore\tDepth\n");
        String[][] lefts = new String[40][];
        for (int i = 0; i < lefts.length; i++) {
            String chr = i < 30 ? "chr1" : "chr2";
            int pos = 100 + (i % 30) * 3;
            String alt = i % 7 == 0 ? "c" : i % 2 == 0 ? "C" : "G";
            lefts[i] = new String[]{chr, Integer.toString(pos), alt};
            left.append(chr).append('\t').append(pos).append("\tA\t").append(alt).append('\t')
                    .append(i % 4 == 0 ? "" : "L" + i).append('\t')
                    .append(i % 5 == 0 ? "" : (i / 4.0) + "0").append('\t')
                    .append(i % 6 == 0 ? "" : "00" + i).append('\n');
        }
        // Several right rows at most positions, some with the left row's Alt and some not, so a
        // left row matches none, one or many.
        StringBuilder right = new StringBuilder("##types:S,I,S,S,S\n#Chrom\tPos\tRef\tAlt\tTag\n");
        List<String[]> rights = new ArrayList<>();
        int tag = 0;
        for (String chr : List.of("chr1", "chr2")) {
            for (int pos = 99; pos < 200; pos++) {
                int copies = (pos * 7) % 5;
                for (int k = 0; k < copies; k++) {
                    String alt = (pos + k) % 3 == 0 ? "G" : "C";
                    String t = tag % 3 == 0 ? "" : "t" + tag;
                    tag++;
                    rights.add(new String[]{chr, Integer.toString(pos), alt});
                    right.append(chr).append('\t').append(pos).append("\tA\t").append(alt).append('\t')
                            .append(t).append('\n');
                }
            }
        }
        Files.writeString(root.resolve("l.gor"), left.toString());
        Files.writeString(root.resolve("r.gor"), right.toString());

        String[] leftLines = left.toString().split("\n");
        String[] rightLines = right.toString().split("\n");
        StringBuilder expected = new StringBuilder(
                "Chrom\tPos\tRef\tAlt\tName\tScore\tDepth\tPosx\tRefx\tAltx\tTag\n");
        int matched = 0;
        for (int l = 0; l < lefts.length; l++) {
            for (int r = 0; r < rights.size(); r++) {
                String[] rr = rights.get(r);
                if (!rr[0].equals(lefts[l][0]) || !rr[1].equals(lefts[l][1])
                        || !rr[2].equals(lefts[l][2].toUpperCase())) continue;
                String rightLine = rightLines[2 + r];
                expected.append(leftLines[2 + l]).append('\t')
                        .append(rightLine.substring(rightLine.indexOf('\t') + 1)).append('\n');
                matched++;
            }
        }
        // Enough matches per left row that they cross output batches at the small sizes.
        org.junit.Assert.assertTrue("matches: " + matched, matched > lefts.length);

        for (int batch : List.of(1, 2, 3, 7, 1024)) {
            Batches.setRows(batch);
            for (String model : RowModels.names()) {
                assertEquals(model + ", " + batch + " rows a batch", expected.toString(),
                        run(root, model, "gor l.gor | varjoin r.gor"));
            }
        }
    }

    private static String run(Path root, String model, String query) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (SimpleContext ctx = new SimpleContext(root, 1, "varjoin-batches")) {
            ctx.setRowModel(RowModels.require(model));
            new ScriptExecutor(ctx).run(query,
                    new StdoutSink(new PrintStream(bytes, true, StandardCharsets.UTF_8)));
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }
}
