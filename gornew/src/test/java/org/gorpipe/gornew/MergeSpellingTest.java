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

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;

/**
 * A value that passes through an operator keeps the spelling it was read with.
 *
 * Reading a numeric column lazily is what preserves it — "0.3010" comes back as "0.3010" and not
 * as "0.301" — and a scan already does. An operator that copies rows has to preserve it too, or
 * the laziness only survives until something merges, sorts or joins.
 */
public class MergeSpellingTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void copyingRowsKeepsTheOriginalSpelling() throws Exception {
        Path root = tmp.getRoot().toPath();
        Files.writeString(root.resolve("a.gor"),
                "##types:S,I,D,I\n#Chrom\tPos\tVal\tN\nchr1\t100\t0.3010\t007\n");

        for (String model : RowModels.names()) {
            assertEquals("model " + model,
                    List.of("chr1\t100\t0.3010\t007", "chr1\t100\t0.3010\t007"),
                    run(root, "gor a.gor | merge a.gor", model));
            assertEquals("model " + model + " sorted",
                    List.of("chr1\t100\t0.3010\t007"),
                    run(root, "gor a.gor | sort genome", model));
        }
    }

    @Test
    public void rowsCopiedByAnInterleavingMergeKeepTheirSpelling() throws Exception {
        // The merge above hands both one-row batches over whole; these two rows interleave, so
        // every value is copied into a new batch — which is where a model with no byte copy
        // parsed "0.3010" and rendered "0.301".
        Path root = tmp.getRoot().toPath();
        Files.writeString(root.resolve("b.gor"), "##types:S,I,D,I\n#Chrom\tPos\tVal\tN\n"
                + "chr1\t100\t0.3010\t007\nchr1\t300\t0.5000\t010\n");

        for (String model : RowModels.names()) {
            assertEquals("model " + model,
                    List.of("chr1\t100\t0.3010\t007", "chr1\t100\t0.3010\t007",
                            "chr1\t300\t0.5000\t010", "chr1\t300\t0.5000\t010"),
                    run(root, "gor b.gor | merge b.gor", model));
        }
    }

    @Test
    public void rowsThatWereFilteredFirstKeepTheirSpellingToo() throws Exception {
        // A WHERE leaves its rows as a view over the batch; a view has to say it still holds the
        // text, or a sort or merge after it parses the value and renders it again.
        Path root = tmp.getRoot().toPath();
        Files.writeString(root.resolve("c.gor"), "##types:S,I,D,I\n#Chrom\tPos\tVal\tN\n"
                + "chr1\t100\t0.3010\t007\nchr1\t200\t0.1000\t001\nchr1\t300\t0.5000\t010\n");

        for (String model : RowModels.names()) {
            assertEquals("model " + model,
                    List.of("chr1\t100\t0.3010\t007", "chr1\t300\t0.5000\t010"),
                    run(root, "gor c.gor | where N != 1 | sort genome -c Val", model));
            assertEquals("model " + model,
                    List.of("chr1\t100\t0.3010\t007", "chr1\t100\t0.3010\t007",
                            "chr1\t300\t0.5000\t010", "chr1\t300\t0.5000\t010"),
                    run(root, "gor c.gor | where N != 1 | merge <c2>".replace("<c2>", "c.gor")
                            + " | where N != 1", model));
        }
    }

    private static List<String> run(Path root, String query, String model) {
        List<String> out = new ArrayList<>();
        StringBuilder sb = new StringBuilder();
        try (SimpleContext ctx = new SimpleContext(root, 1, "spelling")) {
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
