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
 * A left row's matches are written from the left row where it lies, its batch held open until
 * the last of them is written — however the left batches, the right batches and the output
 * batches fall across those matches. The expected rows are worked out here, by brute force,
 * by gornew's interval rule — a right row covers its position up to its Alt's length — which is
 * not how old gorpipe's VARJOIN matches; this pins how matches are written, not that rule.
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
        StringBuilder left = new StringBuilder("##types:S,I,S,D,I\n#Chrom\tPos\tName\tScore\tDepth\n");
        int[][] lefts = new int[40][];
        for (int i = 0; i < lefts.length; i++) {
            String chr = i < 30 ? "chr1" : "chr2";
            int pos = 100 + i * 3;
            lefts[i] = new int[]{i < 30 ? 1 : 2, pos};
            left.append(chr).append('\t').append(pos).append('\t')
                    .append(i % 4 == 0 ? "" : "L" + i).append('\t')
                    .append(i % 5 == 0 ? "" : (i / 4.0) + "0").append('\t')
                    .append(i % 6 == 0 ? "" : "00" + i).append('\n');
        }
        // Right intervals of different widths, so a left row matches none, one or many.
        StringBuilder right = new StringBuilder("##types:S,I,S,S,S\n#Chrom\tPos\tRef\tAlt\tTag\n");
        int[][] rights = new int[30][];
        for (int i = 0; i < rights.length; i++) {
            int chr = i < 22 ? 1 : 2;
            int pos = chr == 1 ? 98 + i * 4 : 185 + (i - 22) * 3;
            int width = 1 + (i * 7) % 13;
            rights[i] = new int[]{chr, pos, width, i};
            right.append("chr").append(chr).append('\t').append(pos).append("\tA\t")
                    .append("C".repeat(width)).append('\t').append(i % 3 == 0 ? "" : "t" + i).append('\n');
        }
        Files.writeString(root.resolve("l.gor"), left.toString());
        Files.writeString(root.resolve("r.gor"), right.toString());

        String[] leftLines = left.toString().split("\n");
        String[] rightLines = right.toString().split("\n");
        StringBuilder expected = new StringBuilder("Chrom\tPos\tName\tScore\tDepth\tRef\tAlt\tTag\n");
        int matched = 0;
        for (int l = 0; l < lefts.length; l++) {
            for (int[] r : rights) {
                if (r[0] != lefts[l][0] || r[1] > lefts[l][1] || r[1] + r[2] <= lefts[l][1]) continue;
                String rightLine = rightLines[2 + r[3]];
                expected.append(leftLines[2 + l]).append('\t')
                        .append(rightLine.substring(rightLine.indexOf('\t', rightLine.indexOf('\t') + 1) + 1))
                        .append('\n');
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
