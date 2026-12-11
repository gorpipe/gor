package org.gorpipe.gornew;

import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.RowModel;
import org.gorpipe.gornew.api.RowModels;
import org.gorpipe.gornew.execution.SimpleContext;
import org.gorpipe.gornew.optimizer.Optimizer;
import org.gorpipe.gornew.parser.QueryParser;
import org.gorpipe.gornew.physical.PhysicalPlan;
import org.gorpipe.gornew.planner.QueryPlanner;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;

/**
 * Text outside ASCII survives a scan of a plain .gor file.
 *
 * The readers hand a field's bytes straight to the row model rather than decoding the line to
 * characters first, since both models store text as UTF-8 anyway. That is only correct because a
 * tab and a newline are single bytes that cannot occur inside a multi-byte character — so the
 * cases that would catch it going wrong are fields holding characters of two, three and four
 * bytes, in a text column and in a column the schema calls numeric.
 */
public class TextScanUnicodeTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static final List<String> MODELS = List.of("heap", "arrow");

    @Test
    public void multiByteCharactersComeBackUnchanged() throws Exception {
        // Two bytes (Grüße), three (変異体), four (an emoji outside the basic plane).
        Path root = write("#Chrom\tPos\tName\n"
                + "chr1\t100\tGrüße\n"
                + "chr1\t200\t変異体\n"
                + "chr1\t300\t🧬-naïve\n");

        for (String model : MODELS) {
            assertEquals("model " + model,
                    List.of("chr1\t100\tGrüße", "chr1\t200\t変異体", "chr1\t300\t🧬-naïve"),
                    run(root, "gor in.gor", model));
        }
    }

    @Test
    public void aNumericColumnHoldingMultiByteTextPassesThrough() throws Exception {
        // Declared INT, holding text that is not a number: the value is kept as it was read, and
        // keeping it as bytes must not corrupt it.
        Path root = write("##types:S,I,I\n#Chrom\tPos\tN\n"
                + "chr1\t100\t7\n"
                + "chr1\t200\tαβγ\n");

        for (String model : MODELS) {
            assertEquals("model " + model, List.of("chr1\t100\t7", "chr1\t200\tαβγ"),
                    run(root, "gor in.gor", model));
        }
    }

    @Test
    public void fieldsSplitOnTheRightBoundaries() throws Exception {
        // A row whose every field is multi-byte, so a split that counted bytes as characters
        // would land inside one of them.
        Path root = write("#Chrom\tPos\tA\tB\tC\n"
                + "chr1\t100\tø\tæ\tå\n");

        for (String model : MODELS) {
            assertEquals("model " + model, List.of("ø\tæ\tå"),
                    run(root, "gor in.gor | select A,B,C", model));
        }
    }

    @Test
    public void filteringComparesTheDecodedValue() throws Exception {
        Path root = write("#Chrom\tPos\tName\n"
                + "chr1\t100\tGrüße\n"
                + "chr1\t200\tplain\n");

        for (String model : MODELS) {
            assertEquals("model " + model, List.of("chr1\t100\tGrüße"),
                    run(root, "gor in.gor | where Name = 'Grüße'", model));
        }
    }

    // --- helpers ---

    private Path write(String content) throws IOException {
        Path root = tmp.getRoot().toPath();
        Files.write(root.resolve("in.gor"), content.getBytes(StandardCharsets.UTF_8));
        return root;
    }

    private static List<String> run(Path root, String query, String model) {
        List<String> out = new ArrayList<>();
        StringBuilder sb = new StringBuilder();
        try (SimpleContext ctx = new SimpleContext(root, 1, "unicode")) {
            RowModel rowModel = RowModels.require(model);
            ctx.setRowModel(rowModel);
            var logical = new QueryParser(ctx).parse(query);
            PhysicalPlan physical = new QueryPlanner().plan(Optimizer.defaults().optimize(logical));
            try (CloseableBatchIterator it = physical.execute(ctx)) {
                while (it.hasNext()) {
                    try (RecordBatch b = it.next()) {
                        for (int r = 0; r < b.rowCount(); r++) {
                            sb.setLength(0);
                            for (int c = 0; c < b.schema().size(); c++) {
                                if (c > 0) sb.append('\t');
                                b.column(c).appendTo(sb, r);
                            }
                            out.add(sb.toString());
                        }
                    }
                }
            }
        }
        return out;
    }
}
