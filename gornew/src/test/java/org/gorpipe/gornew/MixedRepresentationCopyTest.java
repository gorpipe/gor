package org.gorpipe.gornew;

import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.Field;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.RowModel;
import org.gorpipe.gornew.api.RowModels;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.execution.SimpleContext;
import org.gorpipe.gornew.optimizer.Optimizer;
import org.gorpipe.gornew.parser.QueryParser;
import org.gorpipe.gornew.physical.PhysicalPlan;
import org.gorpipe.gornew.planner.QueryPlanner;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;

/**
 * One output column can be handed values that their sources hold differently.
 *
 * A column a reader filled holds its text; the same column seen through a filter, or written by
 * an operator that computed it, arrives as a number. A merge writes both into the same column of
 * the same batch, so a model that settles a column's representation on its first value has to
 * cope with the other kind arriving after. The heap model did not: it appended text to a block
 * it had never allocated and failed with a null array, which only became reachable once a value
 * could be copied as bytes instead of parsed.
 */
public class MixedRepresentationCopyTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static final Schema SCHEMA = Schema.ordered(List.of(
            new Field("Chrom", DataType.STRING),
            new Field("Pos", DataType.INT),
            new Field("Num", DataType.INT)));

    @Test
    public void aBuilderTakesTextAfterANumberInTheSameColumn() {
        for (String model : RowModels.names()) {
            RowModel rowModel = RowModels.require(model);
            try (RowModel.BatchBuilder builder = rowModel.newBuilder(SCHEMA, 2)) {
                builder.setString(0, 0, "chr1");
                builder.setInt(1, 0, 10);
                builder.setInt(2, 0, 7);              // a number decides the column
                builder.setString(0, 1, "chr1");
                builder.setInt(1, 1, 20);
                builder.setFromText(2, 1, "008".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                        0, 3);                        // text for the same column
                try (RecordBatch b = builder.build(2)) {
                    assertEquals("model " + model, "7", render(b, 0, 2));
                    assertEquals("model " + model, "008", render(b, 1, 2));
                }
            }
        }
    }

    @Test
    public void aBuilderTakesANumberAfterTextInTheSameColumn() {
        for (String model : RowModels.names()) {
            RowModel rowModel = RowModels.require(model);
            try (RowModel.BatchBuilder builder = rowModel.newBuilder(SCHEMA, 2)) {
                builder.setString(0, 0, "chr1");
                builder.setInt(1, 0, 10);
                builder.setFromText(2, 0, "008".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                        0, 3);                        // text decides the column
                builder.setString(0, 1, "chr1");
                builder.setInt(1, 1, 20);
                builder.setInt(2, 1, 7);              // a number for the same column
                try (RecordBatch b = builder.build(2)) {
                    assertEquals("model " + model, "008", render(b, 0, 2));
                    assertEquals("model " + model, "7", render(b, 1, 2));
                }
            }
        }
    }

    @Test
    public void filteringOneSideOfAMergeKeepsEveryValue() throws Exception {
        // What the merge-tail benchmark does: a filtered side merged into the whole file. The
        // filtered side's columns are views, which the byte copy declines, while the other
        // side's are the reader's own — the two kinds meet in one output column. Long enough
        // that the merge interleaves rows rather than handing whole batches over untouched.
        Path root = write(4000);

        for (String model : RowModels.names()) {
            List<String> rows = run(root, "gor a.gor | where Pos < 200 | merge a.gor", model);
            assertEquals("model " + model, 4019, rows.size());
            assertEquals("model " + model, "chr1\t10\t1", rows.get(0));
            assertEquals("model " + model, "chr1\t10\t1", rows.get(1));
            assertEquals("model " + model, "chr1\t40000\t4000", rows.get(rows.size() - 1));
        }
    }

    // --- helpers ---

    private static String render(RecordBatch b, int row, int col) {
        StringBuilder sb = new StringBuilder();
        b.column(col).appendTo(sb, row);
        return sb.toString();
    }

    private Path write(int rows) throws IOException {
        Path root = tmp.getRoot().toPath();
        StringBuilder sb = new StringBuilder("##types:S,I,I\n#Chrom\tPos\tNum\n");
        for (int i = 1; i <= rows; i++) {
            sb.append("chr1\t").append(i * 10).append('\t').append(i).append('\n');
        }
        Files.writeString(root.resolve("a.gor"), sb.toString());
        return root;
    }

    private static List<String> run(Path root, String query, String model) {
        List<String> out = new ArrayList<>();
        StringBuilder sb = new StringBuilder();
        try (SimpleContext ctx = new SimpleContext(root, 1, "mixed")) {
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
