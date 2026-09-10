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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * A numeric column keeps the text it was read as until something asks for a number.
 *
 * Both row models do this, and it shows up in three ways that are worth pinning: a value that
 * passes through keeps its own spelling, arithmetic on it still works, and a value that is not a
 * number is only rejected when something reads it as one.
 */
public class LazyParsingTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static final List<String> MODELS = List.of("heap", "arrow");

    @Test
    public void aPassedThroughValueKeepsItsOwnSpelling() throws Exception {
        // Declared DOUBLE, written with a trailing zero and a leading plus. Parsing and
        // reformatting would return 0.301 and 7.0; nothing here needs a number, so nothing is
        // parsed and the file's own text comes back.
        Path root = write("##types:S,I,D,I\n#Chrom\tPos\tVal\tN\nchr1\t100\t0.3010\t007\n");

        for (String model : MODELS) {
            assertEquals("model " + model,
                    List.of("chr1\t100\t0.3010\t007"), run(root, "gor in.gor", model));
        }
    }

    @Test
    public void arithmeticStillReadsTheNumber() throws Exception {
        Path root = write("##types:S,I,D,I\n#Chrom\tPos\tVal\tN\nchr1\t100\t0.3010\t007\n");

        for (String model : MODELS) {
            assertEquals("model " + model, List.of("0.602\t14"),
                    run(root, "gor in.gor | calc A Val * 2 | calc B N * 2 | select A,B", model));
        }
    }

    @Test
    public void aValueThatIsNotANumberPassesThroughUntouched() throws Exception {
        // Declared INT, holding text. Old gorpipe passes this through as well: its own typing is
        // inferred, and a row it does not compute on is never parsed.
        Path root = write("##types:S,I,I\n#Chrom\tPos\tN\nchr1\t100\t7\nchr1\t200\tnotanint\n");

        for (String model : MODELS) {
            assertEquals("model " + model,
                    List.of("chr1\t100\t7", "chr1\t200\tnotanint"),
                    run(root, "gor in.gor", model));
        }
    }

    @Test
    public void aValueThatIsNotANumberFailsWhenReadAsOne() throws Exception {
        Path root = write("##types:S,I,I\n#Chrom\tPos\tN\nchr1\t100\t7\nchr1\t200\tnotanint\n");

        for (String model : MODELS) {
            try {
                run(root, "gor in.gor | calc D N * 2", model);
                fail("expected reading 'notanint' as a number to fail under " + model);
            } catch (RuntimeException expected) {
                String message = String.valueOf(expected.getMessage());
                assertTrue("unhelpful message under " + model + ": " + message,
                        message.contains("notanint") || expected.getCause() != null);
            }
        }
    }

    @Test
    public void anIntegralColumnStillAcceptsADecimalRendering() throws Exception {
        // A LONG that travelled through a double column arrives as "42.0", which is accepted;
        // a real fraction is not, and that check now happens on read rather than on write.
        Path root = write("##types:S,I,L\n#Chrom\tPos\tN\nchr1\t100\t42.0\n");

        for (String model : MODELS) {
            assertEquals("model " + model, List.of("84"),
                    run(root, "gor in.gor | calc D N * 2 | select D", model));
        }
    }

    @Test
    public void nullsAndEmptyCellsSurvive() throws Exception {
        Path root = write("##types:S,I,I,D\n#Chrom\tPos\tN\tVal\n"
                + "chr1\t100\t\t1.5\nchr1\t200\t7\t\n");

        for (String model : MODELS) {
            assertEquals("model " + model,
                    List.of("chr1\t100\t\t1.5", "chr1\t200\t7\t"),
                    run(root, "gor in.gor", model));
        }
    }

    @Test
    public void aComputedColumnIsStillTyped() throws Exception {
        // The lazy path is for values that arrive as text; an operator's own output is written
        // through a typed setter and is a number from the start, so it renders as one.
        Path root = write("##types:S,I,I\n#Chrom\tPos\tN\nchr1\t100\t7\n");

        for (String model : MODELS) {
            assertEquals("model " + model, List.of("14"),
                    run(root, "gor in.gor | calc D N * 2 | select D", model));
        }
    }

    // --- helpers ---

    private Path write(String content) throws IOException {
        Path root = tmp.getRoot().toPath();
        Files.writeString(root.resolve("in.gor"), content);
        return root;
    }

    private static List<String> run(Path root, String query, String model) {
        List<String> out = new ArrayList<>();
        StringBuilder sb = new StringBuilder();
        try (SimpleContext ctx = new SimpleContext(root, 1, "lazy")) {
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
