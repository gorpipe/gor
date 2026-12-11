package org.gorpipe.gornew;

import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.RowModel;
import org.gorpipe.gornew.api.RowModels;
import org.gorpipe.gornew.api.kernels.AggregateKernel;
import org.gorpipe.gornew.api.kernels.CompareOp;
import org.gorpipe.gornew.api.kernels.FilterKernel;
import org.gorpipe.gornew.api.kernels.KeyKernel;
import org.gorpipe.gornew.api.kernels.Kernels;
import org.gorpipe.gornew.api.kernels.PositionKernel;
import org.gorpipe.gornew.api.kernels.RenderKernel;
import org.gorpipe.gornew.api.kernels.RunKernel;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Every registered row model has to answer every query the same way.
 *
 * A model earns its speed by holding data its own way and by supplying kernels that read that
 * storage directly, and both are places where one model can quietly diverge from the others. This
 * runs the operator surface under every model {@link RowModels} offers and requires the output to
 * match, so a new model — or a new kernel — has to agree before it can ship rather than being
 * checked only where a benchmark case happens to cover it.
 *
 * The first model registered is the reference, and every other is compared against it.
 */
public class RowModelConformanceTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    /**
     * The operator surface, including the shapes that decide which path is taken: GROUP with and
     * without -gc (the kernel path only applies without), aggregates the kernels cover and ones
     * they do not, text and numeric predicates, and a query per data quirk.
     */
    private static final List<String> QUERIES = List.of(
            "gor in.gor",
            "gor in.gor | top 3",
            "gor in.gor | select Chrom,Pos,Gene",
            "gor in.gor | where Count > 20",
            "gor in.gor | where Gene = 'BRCA1'",
            "gor in.gor | where Gene >= 'B'",
            "gor in.gor | where Count > 20 and Val < 5.0",
            "gor in.gor | where Count > 20 or Gene = 'BRCA2'",
            "gor in.gor | where Pos < Count",
            "gor in.gor | calc D Count * 2",
            "gor in.gor | calc D Val * 2 | select Chrom,Pos,D",
            "gor in.gor | calc L len(Gene) | calc U upper(Gene) | calc S substr(Gene,0,2)",
            "gor in.gor | merge in.gor",
            "gor in.gor | join -snpsnp in.gor",
            "gor in.gor | leftjoin -snpsnp in.gor",
            "gor in.gor | sort genome",
            "gor in.gor | sort 1000",
            // Aggregates the kernels cover, without -gc: the run path.
            "gor in.gor | group 1000 -count",
            "gor in.gor | group 1000 -sum -ic Count",
            "gor in.gor | group 1000 -avg -fc Val",
            "gor in.gor | group 1000 -min -max -ic Count",
            "gor in.gor | group chrom -sum -ic Count",
            "gor in.gor | group genome -count",
            // Aggregates the kernels do not cover, and grouping that has no runs: the row path.
            "gor in.gor | group 1000 -std -fc Val",
            "gor in.gor | group 1000 -med -fc Val",
            "gor in.gor | group 1000 -set -sc Gene",
            "gor in.gor | group 1000 -cdist",
            "gor in.gor | group 1000 -gc Gene -count",
            "gor in.gor | group 1000 -gc Gene -sum -ic Count",
            "gor in.gor | group 1000 -count -gc Chrom");

    @Test
    public void everyModelAgreesOnEveryQuery() throws Exception {
        Path root = fixture();
        List<String> models = RowModels.names();
        assertTrue("expected more than one model to compare", models.size() > 1);

        String reference = models.get(0);
        for (String query : QUERIES) {
            List<String> expected = attempt(root, query, reference);
            for (String model : models.subList(1, models.size())) {
                assertEquals("model '" + model + "' disagrees with '" + reference
                        + "' on: " + query, expected, attempt(root, query, model));
            }
        }
    }

    @Test
    public void everyModelsKernelsAgreeWithTheGenericOnes() throws Exception {
        Path root = fixture();

        // The kernels are the part of a model that reads its own storage, so they are compared
        // against the generic implementations over the very same columns.
        for (String model : RowModels.names()) {
            RowModel rowModel = RowModels.require(model);
            try {
                AggregateKernel aggregate = rowModel.kernel(AggregateKernel.class)
                        .orElseGet(Kernels::genericAggregate);
                RunKernel runs = rowModel.kernel(RunKernel.class).orElseGet(Kernels::genericRun);
                FilterKernel filter = rowModel.kernel(FilterKernel.class)
                        .orElseGet(Kernels::genericFilter);
                PositionKernel positions = rowModel.kernel(PositionKernel.class)
                        .orElseGet(Kernels::genericPositions);
                KeyKernel keys = rowModel.kernel(KeyKernel.class).orElseGet(Kernels::genericKeys);
                RenderKernel renderer = rowModel.kernel(RenderKernel.class)
                        .orElseGet(Kernels::genericRender);

                try (SimpleContext ctx = new SimpleContext(root, 1, "conformance")) {
                    ctx.setRowModel(rowModel);
                    var logical = new QueryParser(ctx).parse("gor in.gor");
                    PhysicalPlan plan =
                            new QueryPlanner().plan(Optimizer.defaults().optimize(logical));
                    try (CloseableBatchIterator it = plan.execute(ctx)) {
                        while (it.hasNext()) {
                            try (RecordBatch b = it.next()) {
                                int rows = b.rowCount();
                                assertKeysAgree(model, keys, b, rows);
                                for (int c = 0; c < b.schema().size(); c++) {
                                    var column = b.column(c);
                                    String where = model + " column " + b.schema().field(c).name();
                                    assertEquals(where + " countNonNull",
                                            Kernels.genericAggregate().countNonNull(column, 0, rows),
                                            aggregate.countNonNull(column, 0, rows));
                                    // A partial range too, since Arrow answers a whole column from
                                    // its own null count and a range by scanning.
                                    int mid = rows / 2;
                                    assertEquals(where + " countNonNull(range)",
                                            Kernels.genericAggregate().countNonNull(column, 1, mid),
                                            aggregate.countNonNull(column, 1, mid));
                                    assertEquals(where + " runEnd",
                                            Kernels.genericRun().runEnd(column, 0, rows),
                                            runs.runEnd(column, 0, rows));
                                    assertFilterAgrees(where, filter, column, rows);
                                    assertRenderAgrees(where, renderer, column, rows);
                                    if (b.schema().field(c).type().isNumeric()) {
                                        assertEquals(where + " positions",
                                                readPositions(Kernels.genericPositions(), column, rows),
                                                readPositions(positions, column, rows));
                                    }
                                    if (b.schema().field(c).type().isNumeric()) {
                                        assertEquals(where + " stats",
                                                Kernels.genericAggregate().stats(column, 0, rows),
                                                aggregate.stats(column, 0, rows));
                                        assertEquals(where + " stats(range)",
                                                Kernels.genericAggregate().stats(column, 1, mid),
                                                aggregate.stats(column, 1, mid));
                                    }
                                }
                            }
                        }
                    }
                }
            } finally {
                rowModel.close();
            }
        }
    }

    /**
     * Requires a model's filter kernel to select exactly the rows the generic one selects.
     *
     * Every operator and both operand shapes: a column against a constant that matches some rows,
     * one that matches none, and a text comparison — where a model comparing bytes has to order
     * them the way String.compareTo orders characters.
     */
    private static void assertFilterAgrees(String where, FilterKernel filter,
                                           org.gorpipe.gornew.api.ColumnVector column, int rows) {
        for (CompareOp op : CompareOp.values()) {
            if (column.type().isNumeric()) {
                for (double constant : new double[]{0, 1, 20, 20.5, -1, 1000}) {
                    assertEquals(where + " " + op + " " + constant,
                            filtered(Kernels.genericFilter(), column, op, constant, rows),
                            filtered(filter, column, op, constant, rows));
                }
            } else {
                for (String constant : List.of("", "A", "BRCA1", "BRCA2", "z")) {
                    assertEquals(where + " " + op + " '" + constant + "'",
                            filteredText(Kernels.genericFilter(), column, op, constant, rows),
                            filteredText(filter, column, op, constant, rows));
                }
            }
        }
    }

    private static String filtered(FilterKernel kernel, org.gorpipe.gornew.api.ColumnVector column,
                                   CompareOp op, double constant, int rows) {
        boolean[] out = new boolean[rows];
        org.gorpipe.gornew.api.NullBitmap nulls = new org.gorpipe.gornew.api.NullBitmap(rows);
        if (!kernel.compareToConstant(column, op, constant, 0, rows, out, nulls)) return "declined";
        return render(out, nulls, rows);
    }

    private static String filteredText(FilterKernel kernel,
                                       org.gorpipe.gornew.api.ColumnVector column,
                                       CompareOp op, String constant, int rows) {
        boolean[] out = new boolean[rows];
        org.gorpipe.gornew.api.NullBitmap nulls = new org.gorpipe.gornew.api.NullBitmap(rows);
        if (!kernel.compareToText(column, op, constant, 0, rows, out, nulls)) return "declined";
        return render(out, nulls, rows);
    }

    /**
     * The key kernel's hash has to be the hash of the values it stands for.
     *
     * This is the invariant that would not fail outright if it broke: a hash that disagrees with
     * the stored key's own hash splits one group into several, and the query still returns rows.
     * Checked for single and compound keys, over a text column, a numeric one and a column with a
     * null in it — a null key counts as the empty string.
     */
    private static void assertKeysAgree(String model, KeyKernel keys, RecordBatch b, int rows) {
        int[][] keySets = {{2}, {3}, {0}, {0, 2}, {2, 3}, {0, 2, 3}};
        for (int[] cols : keySets) {
            for (int r = 0; r < rows; r++) {
                String[] values = new String[cols.length];
                for (int i = 0; i < cols.length; i++) {
                    var v = b.column(cols[i]);
                    values[i] = v.isNull(r) ? "" : v.getString(r);
                }
                String where = model + " key " + java.util.Arrays.toString(cols) + " row " + r;
                assertEquals(where + " hash", KeyKernel.hashValues(values),
                        keys.hashRow(b, r, cols));
                assertTrue(where + " should match its own values",
                        keys.rowMatches(b, r, cols, values));
                // And must not match something else.
                String[] other = values.clone();
                other[0] = other[0] + "x";
                assertTrue(where + " should not match altered values",
                        !keys.rowMatches(b, r, cols, other));
            }
        }
    }

    /**
     * What a kernel renders has to be what the value is.
     *
     * The bytes it writes, decoded, must equal the characters appendTo produces — otherwise output
     * differs by row model, which is the one thing a reader of results cannot be asked to allow
     * for. A kernel that declines a column is fine; the caller then builds the characters.
     */
    private static void assertRenderAgrees(String where, RenderKernel renderer,
                                           org.gorpipe.gornew.api.ColumnVector column, int rows) {
        byte[] buffer = new byte[4096];
        StringBuilder expected = new StringBuilder();
        for (int r = 0; r < rows; r++) {
            expected.setLength(0);
            column.appendTo(expected, r);
            int written = renderer.render(column, r, buffer, 0);
            if (written == RenderKernel.DECLINED) continue;
            assertTrue(where + " row " + r + " needs more than upperBound promised",
                    written <= renderer.upperBound(column, r));
            String rendered = new String(buffer, 0, written, StandardCharsets.UTF_8);
            assertEquals(where + " render row " + r, expected.toString(), rendered);
        }
    }

    /** The positions a kernel reads, as text, so a mismatch is legible. */
    private static String readPositions(PositionKernel kernel,
                                        org.gorpipe.gornew.api.ColumnVector column, int rows) {
        long[] out = new long[rows];
        if (!kernel.positions(column, 0, rows, out)) return "declined";
        return java.util.Arrays.toString(out);
    }

    private static String render(boolean[] out, org.gorpipe.gornew.api.NullBitmap nulls, int rows) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < rows; i++) {
            sb.append(nulls.isNull(i) ? '?' : (out[i] ? '1' : '0'));
        }
        return sb.toString();
    }

    // --- helpers ---

    /**
     * Rows across two chromosomes and several bins, with a null in a numeric column, a repeated
     * group key and a value outside ASCII — the quirks that separate the models.
     */
    private Path fixture() throws IOException {
        Path root = tmp.getRoot().toPath();
        Files.writeString(root.resolve("in.gor"),
                "##types:S,I,S,I,D\n"
                        + "#Chrom\tPos\tGene\tCount\tVal\n"
                        + "chr1\t10\tBRCA1\t5\t1.5\n"
                        + "chr1\t20\tBRCA1\t25\t2.5\n"
                        + "chr1\t1200\tBRCA2\t30\t0.5\n"
                        + "chr1\t1300\tnaïve\t\t3.5\n"
                        + "chr2\t10\tBRCA2\t15\t4.5\n"
                        + "chr2\t20\tBRCA1\t35\t5.5\n",
                StandardCharsets.UTF_8);
        return root;
    }

    /** Runs a query, naming the model and the query if it throws — which is a failure too. */
    private static List<String> attempt(Path root, String query, String model) {
        try {
            return run(root, query, model);
        } catch (RuntimeException e) {
            throw new AssertionError("model '" + model + "' failed on: " + query, e);
        }
    }

    private static List<String> run(Path root, String query, String model) {
        List<String> out = new ArrayList<>();
        StringBuilder sb = new StringBuilder();
        try (SimpleContext ctx = new SimpleContext(root, 1, "conformance")) {
            ctx.setRowModel(RowModels.require(model));
            var logical = new QueryParser(ctx).parse(query);
            PhysicalPlan physical = new QueryPlanner().plan(Optimizer.defaults().optimize(logical));
            // The header is part of the answer: a model that types a column differently shows up
            // here rather than only in the values.
            Map<String, String> schema = new LinkedHashMap<>();
            for (var f : physical.schema().fields()) schema.put(f.name(), f.type().name());
            out.add(schema.toString());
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
