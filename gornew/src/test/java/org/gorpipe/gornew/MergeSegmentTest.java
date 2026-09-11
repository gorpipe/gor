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

/**
 * The merge against a plainly written reference, over inputs that make it take each of its routes.
 *
 * It no longer decides and copies a row at a time: it plans a stretch of output rows and then
 * copies them a column at a time, takes the rest of a batch in one run when only one side is
 * left, and hands over a whole batch untouched once the other side has ended. Those routes are
 * chosen from batch boundaries and input lengths, which no single input shape exercises — hence
 * one reference and several shapes, each long enough to cross the 1024-row batches the reader and
 * the merge both work in.
 */
public class MergeSegmentTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static final List<String> MODELS = List.of("heap", "arrow");

    @Test
    public void interleavedThroughout() throws Exception {
        // Every other row from each side, across thousands of rows and several batches.
        List<String> a = rows("chr1", 0, 3000, 2);
        List<String> b = rows("chr1", 1, 3000, 2);
        assertMergesLikeTheReference(a, b);
    }

    @Test
    public void oneSideMuchShorter() throws Exception {
        // The tail of the long side is whole batches nobody has read part of, which is what the
        // hand-over path is for.
        List<String> a = rows("chr1", 0, 5000, 1);
        List<String> b = rows("chr1", 0, 10, 1);
        assertMergesLikeTheReference(a, b);
    }

    @Test
    public void oneSideEmpty() throws Exception {
        assertMergesLikeTheReference(rows("chr1", 0, 2500, 1), List.of());
        assertMergesLikeTheReference(List.of(), rows("chr1", 0, 2500, 1));
    }

    @Test
    public void disjointChromosomes() throws Exception {
        // Long runs from one side then the other, which is what merging separate files looks
        // like — and what the bulk run is there for.
        List<String> a = rows("chr1", 0, 2500, 1);
        List<String> b = rows("chr2", 0, 2500, 1);
        assertMergesLikeTheReference(a, b);
    }

    @Test
    public void everyRowTiedOnTheSamePosition() throws Exception {
        // Ties go to the left side, and the order among them has to be the input's.
        List<String> a = new ArrayList<>();
        List<String> b = new ArrayList<>();
        for (int i = 0; i < 2500; i++) {
            a.add("chr1\t100\tA" + i);
            b.add("chr1\t100\tB" + i);
        }
        assertMergesLikeTheReference(a, b);
    }

    @Test
    public void unevenRunsAcrossBatchBoundaries() throws Exception {
        // Runs of varying length, so segments end mid-run as often as not.
        List<String> a = new ArrayList<>();
        List<String> b = new ArrayList<>();
        int posA = 0;
        int posB = 0;
        for (int i = 0; i < 3000; i++) {
            if (i % 7 < 3) a.add("chr1\t" + (posA += 3) + "\tA" + i);
            else b.add("chr1\t" + (posB += 2) + "\tB" + i);
        }
        assertMergesLikeTheReference(a, b);
    }

    // --- helpers ---

    /** Rows on one chromosome, {@code count} of them, positions stepping by {@code step}. */
    private static List<String> rows(String chrom, int first, int count, int step) {
        List<String> out = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            int pos = first + i * step;
            out.add(chrom + "\t" + pos + "\t" + chrom + "-" + pos);
        }
        return out;
    }

    private void assertMergesLikeTheReference(List<String> left, List<String> right)
            throws IOException {
        Path root = tmp.getRoot().toPath();
        write(root.resolve("a.gor"), left);
        write(root.resolve("b.gor"), right);
        List<String> expected = referenceMerge(left, right);
        for (String model : MODELS) {
            assertEquals("model " + model, expected, run(root, "gor a.gor | merge b.gor", model));
        }
    }

    /**
     * The merge written the obvious way: take whichever side is next, ties to the left.
     *
     * Chromosomes order by name and positions by number, which is what the operator does.
     */
    private static List<String> referenceMerge(List<String> left, List<String> right) {
        List<String> out = new ArrayList<>(left.size() + right.size());
        int i = 0;
        int j = 0;
        while (i < left.size() || j < right.size()) {
            if (j == right.size()) out.add(left.get(i++));
            else if (i == left.size()) out.add(right.get(j++));
            else out.add(compareKey(left.get(i), right.get(j)) <= 0 ? left.get(i++) : right.get(j++));
        }
        return out;
    }

    private static int compareKey(String a, String b) {
        String[] fa = a.split("\t");
        String[] fb = b.split("\t");
        int c = fa[0].compareTo(fb[0]);
        if (c != 0) return c;
        return Integer.compare(Integer.parseInt(fa[1]), Integer.parseInt(fb[1]));
    }

    private static void write(Path file, List<String> rows) throws IOException {
        StringBuilder sb = new StringBuilder("#Chrom\tPos\tName\n");
        for (String r : rows) sb.append(r).append('\n');
        Files.writeString(file, sb.toString());
    }

    private static List<String> run(Path root, String query, String model) {
        List<String> out = new ArrayList<>();
        StringBuilder sb = new StringBuilder();
        try (SimpleContext ctx = new SimpleContext(root, 1, "merge-seg")) {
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
