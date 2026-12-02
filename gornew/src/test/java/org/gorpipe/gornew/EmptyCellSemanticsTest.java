package org.gorpipe.gornew;

import gorsat.TestUtils;
import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.RowModels;
import org.gorpipe.gornew.execution.SimpleContext;
import org.gorpipe.gornew.logical.LogicalPlan;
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
 * Empty cells in comparisons and numeric sorts answer as old gorpipe answers.
 *
 * Old gorpipe has no nulls: an empty cell is text, and a numeric command reads it the way its
 * parser reads empty text — 0 in an integer column, NaN in a floating-point one, the empty string
 * in a text one. gornew held empty cells as nulls and let a null comparison drop the row, so
 * {@code where Count < 500} lost every row with no Count, and a numeric sort put them first where
 * old gorpipe puts them last. Old gorpipe, run end to end on the same file, is the reference.
 *
 * Both with declared types and without: a file without a types line leaves old gorpipe to infer
 * the types from the data, so an integer column and a floating-point one read their empty cells
 * differently there too.
 */
public class EmptyCellSemanticsTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static final List<String> QUERIES = List.of(
            "where Num < 5", "where Num > 5", "where Num = 0", "where Num != 0",
            "where Num <= 0", "where Num >= 0",
            "where Frac < 1.5", "where Frac > 1.5", "where Frac = 0", "where Frac != 0",
            "where Frac <= 1.5", "where Frac >= 1.5",
            "where Word = ''", "where Word < 'b'", "where Word != 'x'",
            "where Num < Frac", "where Num > 5 and Frac < 2", "where Num > 5 or Frac < 2",
            "sort genome -c Num:n", "sort genome -c Frac:n", "sort genome -c Num:rn",
            "sort genome -c Frac:rn", "sort genome -c Word", "sort genome -c Word:r",
            "where Num + 1 > 0", "where Frac * 2 != 0", "where Num - 1 < 0",
            "calc X Num + 1", "calc X Frac * 2", "calc X Num + Frac", "calc X Num / 2",
            "calc X Num * 2", "calc X Num - 3",
            "group 1000 -sum -ic Num", "group 1000 -avg -ic Num", "group 1000 -min -max -ic Num",
            "group 1000 -sum -fc Frac", "group 1000 -avg -fc Frac", "group 1000 -min -max -fc Frac",
            "group 1000 -count");

    @Test
    public void declaredTypesAnswerAsOldGorpipe() throws Exception {
        assertAllMatch(true);
    }

    @Test
    public void inferredTypesAnswerAsOldGorpipe() throws Exception {
        assertAllMatch(false);
    }

    private void assertAllMatch(boolean typed) throws IOException {
        Path root = tmp.getRoot().toPath();
        Files.writeString(root.resolve("in.gor"), fixture(typed));
        List<String> mismatches = new ArrayList<>();
        for (String step : QUERIES) {
            String q = "gor in.gor | " + step;
            List<String> expected = old(root, q);
            for (String model : List.of("heap", "arrow", "line")) {
                List<String> actual = gornew(root, q, model);
                if (!expected.equals(actual)) {
                    mismatches.add(step + " under " + model + ": old " + expected.size()
                            + " rows, gornew " + actual.size()
                            + (expected.size() == actual.size() ? " (order differs)" : ""));
                }
            }
        }
        assertEquals((typed ? "declared" : "inferred") + " types:\n" + String.join("\n", mismatches),
                0, mismatches.size());
    }

    @Test
    public void probeMixed() throws Exception {
        Path root = tmp.getRoot().toPath();
        Files.writeString(root.resolve("in.gor"), fixture(true));
        for (String q : List.of("gor in.gor | where Num < Frac", "gor in.gor | calc X Num + Frac")) {
            List<String> o = old(root, q), n = gornew(root, q, "heap");
            System.out.println("PROBE " + q);
            for (int i = 0; i < Math.min(12, Math.max(o.size(), n.size())); i++) {
                System.out.println("PROBE  old[" + (i < o.size() ? o.get(i) : "-") + "]  new[" + (i < n.size() ? n.get(i) : "-") + "]");
            }
        }
    }

    /** Integers, decimals and words, with every third, fourth and fifth cell empty respectively. */
    private static String fixture(boolean typed) {
        StringBuilder sb = new StringBuilder();
        if (typed) sb.append("##types:S,I,I,D,S\n");
        sb.append("#Chrom\tPos\tNum\tFrac\tWord\n");
        String[] words = {"apple", "", "banana", "x", "cherry"};
        for (int i = 0; i < 60; i++) {
            sb.append("chr1\t").append(100 + (i / 3) * 10).append('\t')
              .append(i % 3 == 0 ? "" : String.valueOf((i * 7) % 11 - 2)).append('\t')
              .append(i % 4 == 0 ? "" : String.format(java.util.Locale.ROOT, "%.2f", (i % 9) / 3.0))
              .append('\t')
              .append(i % 5 == 0 ? "" : words[i % words.length]).append('\n');
        }
        return sb.toString();
    }

    private static List<String> old(Path root, String q) {
        String out = TestUtils.runGorPipe(q, root.toString(), false, "");
        List<String> rows = new ArrayList<>(List.of(out.split("\n")));
        rows.remove(0);
        return rows;
    }

    private static List<String> gornew(Path root, String q, String model) {
        List<String> out = new ArrayList<>();
        StringBuilder sb = new StringBuilder();
        try (SimpleContext ctx = new SimpleContext(root, 1, "empty")) {
            ctx.setRowModel(RowModels.require(model));
            LogicalPlan logical = Optimizer.defaults().optimize(new QueryParser(ctx).parse(q));
            PhysicalPlan plan = new QueryPlanner().plan(logical);
            try (CloseableBatchIterator it = plan.execute(ctx)) {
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
