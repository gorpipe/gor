package org.gorpipe.gornew;

import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataSource;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.ExecutionContext;
import org.gorpipe.gornew.api.Field;
import org.gorpipe.gornew.api.IntColumn;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.api.StringColumn;
import org.gorpipe.gornew.optimizer.Optimizer;
import org.gorpipe.gornew.parser.QueryParser;
import org.gorpipe.gornew.physical.PhysicalPlan;
import org.gorpipe.gornew.planner.QueryPlanner;
import org.gorpipe.gornew.sources.MemoryDataSource;
import org.junit.Test;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;

public class MergeTest {

    private static MemoryDataSource rows(String name, String[] chrs, int[] poses) {
        Schema schema = Schema.ordered(List.of(
                new Field("Chrom", DataType.STRING),
                new Field("Pos", DataType.INT),
                new Field("Src", DataType.STRING)));
        String[] srcs = new String[chrs.length];
        java.util.Arrays.fill(srcs, name);
        RecordBatch b = RecordBatch.of(schema,
                List.of((ColumnVector) new StringColumn(chrs), new IntColumn(poses), new StringColumn(srcs)),
                chrs.length);
        return new MemoryDataSource(schema, List.of(b));
    }

    @Test
    public void mergeTwoOrderedSources() {
        MemoryDataSource a = rows("A", new String[]{"chr1", "chr1", "chr2"}, new int[]{100, 300, 100});
        MemoryDataSource b = rows("B", new String[]{"chr1", "chr2", "chr2"}, new int[]{200, 50, 150});

        ExecutionContext ctx = new ExecutionContext() {
            public Path projectRoot() { return Paths.get("."); }
            public int parallelism() { return 1; }
            public String queryId() { return "t"; }
            public DataSource open(String path) { return path.equals("a") ? a : b; }
        };

        List<String> rows = run(ctx, "gor a | merge b");
        assertEquals(6, rows.size());
        assertEquals("chr1\t100\tA", rows.get(0));
        assertEquals("chr1\t200\tB", rows.get(1));
        assertEquals("chr1\t300\tA", rows.get(2));
        assertEquals("chr2\t50\tB", rows.get(3));
        assertEquals("chr2\t100\tA", rows.get(4));
        assertEquals("chr2\t150\tB", rows.get(5));
    }

    /**
     * Rows at the same position go left first — not by the rest of their text, as old gorpipe's
     * MERGE has them — unless -c names columns to order them by.
     */
    @Test
    public void rowsAtTheSamePositionGoLeftFirstUnlessDashCOrdersThem() {
        Schema schema = Schema.ordered(List.of(
                new Field("Chrom", DataType.STRING),
                new Field("Pos", DataType.INT),
                new Field("Name", DataType.STRING),
                new Field("Num", DataType.INT)));
        MemoryDataSource a = new MemoryDataSource(schema, List.of(RecordBatch.of(schema,
                List.of((ColumnVector) new StringColumn(new String[]{"chr1", "chr1", "chr1"}),
                        new IntColumn(new int[]{100, 100, 200}),
                        new StringColumn(new String[]{"z", "m", "q"}),
                        new IntColumn(new int[]{9, 30, 1})), 3)));
        MemoryDataSource b = new MemoryDataSource(schema, List.of(RecordBatch.of(schema,
                List.of((ColumnVector) new StringColumn(new String[]{"chr1", "chr1"}),
                        new IntColumn(new int[]{100, 200}),
                        new StringColumn(new String[]{"a", "q"}),
                        new IntColumn(new int[]{10, 1})), 2)));
        ExecutionContext ctx = new ExecutionContext() {
            public Path projectRoot() { return Paths.get("."); }
            public int parallelism() { return 1; }
            public String queryId() { return "t"; }
            public DataSource open(String path) { return path.equals("a") ? a : b; }
        };
        assertEquals(List.of("chr1\t100\tz\t9", "chr1\t100\tm\t30", "chr1\t100\ta\t10",
                "chr1\t200\tq\t1", "chr1\t200\tq\t1"), run(ctx, "gor a | merge b"));
        // By Name as text: a right row goes first only while it is strictly before the left one.
        assertEquals(List.of("chr1\t100\ta\t10", "chr1\t100\tz\t9", "chr1\t100\tm\t30",
                "chr1\t200\tq\t1", "chr1\t200\tq\t1"), run(ctx, "gor a | merge -c Name b"));
        // By Num as text, "10" < "9"; as a number, 9 < 10.
        assertEquals(List.of("chr1\t100\ta\t10", "chr1\t100\tz\t9", "chr1\t100\tm\t30",
                "chr1\t200\tq\t1", "chr1\t200\tq\t1"), run(ctx, "gor a | merge -c Num b"));
        assertEquals(List.of("chr1\t100\tz\t9", "chr1\t100\ta\t10", "chr1\t100\tm\t30",
                "chr1\t200\tq\t1", "chr1\t200\tq\t1"), run(ctx, "gor a | merge -c Num:n b"));
        // Reversed, 10 goes before 9, so the right row goes first again.
        assertEquals(List.of("chr1\t100\ta\t10", "chr1\t100\tz\t9", "chr1\t100\tm\t30",
                "chr1\t200\tq\t1", "chr1\t200\tq\t1"), run(ctx, "gor a | merge -c Num:rn b"));
        // Text that is not a number fails, as in old gorpipe.
        try {
            run(ctx, "gor a | merge -c Name:n b");
            org.junit.Assert.fail("compared text as a number");
        } catch (IllegalArgumentException expected) {
            org.junit.Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("not a number"));
        }
    }

    /**
     * A decimal compared as text is compared as the text it is written out as — 1.0E-5 before
     * 2.0E-6, as text — wherever the column lies, as here behind a WHERE's selection, which the
     * model cannot write out straight from its storage.
     */
    @Test
    public void decimalsComparedAsTextCompareAsTheyAreWrittenOut() {
        Schema schema = Schema.ordered(List.of(new Field("Chrom", DataType.STRING),
                new Field("Pos", DataType.INT), new Field("X", DataType.DOUBLE)));
        MemoryDataSource a = new MemoryDataSource(schema, List.of(RecordBatch.of(schema,
                List.of((ColumnVector) new StringColumn(new String[]{"chr1", "chr1"}),
                        new IntColumn(new int[]{100, 200}),
                        new org.gorpipe.gornew.api.DoubleColumn(new double[]{0.00001, -1})), 2)));
        MemoryDataSource b = new MemoryDataSource(schema, List.of(RecordBatch.of(schema,
                List.of((ColumnVector) new StringColumn(new String[]{"chr1"}),
                        new IntColumn(new int[]{100}),
                        new org.gorpipe.gornew.api.DoubleColumn(new double[]{0.000002})), 1)));
        ExecutionContext ctx = new ExecutionContext() {
            public Path projectRoot() { return Paths.get("."); }
            public int parallelism() { return 1; }
            public String queryId() { return "t"; }
            public DataSource open(String path) { return path.equals("a") ? a : b; }
        };
        List<String> plain = run(ctx, "gor a | merge -c X b");
        assertEquals(List.of("chr1\t100\t1.0E-5", "chr1\t100\t2.0E-6", "chr1\t200\t-1.0"), plain);
        assertEquals(plain.subList(0, 2), run(ctx, "gor a | where X > 0 | merge -c X b"));
    }

    /**
     * The columns, as old gorpipe has them: the left's then the right's own, or with -i those
     * both have in the right's order; a side's missing columns hold -e's value; -s adds Source.
     */
    @Test
    public void optionsChooseTheColumnsAndFillTheMissingOnes() {
        Schema ls = Schema.ordered(List.of(new Field("Chrom", DataType.STRING),
                new Field("Pos", DataType.INT), new Field("A", DataType.STRING),
                new Field("B", DataType.INT)));
        Schema rs = Schema.ordered(List.of(new Field("Chrom", DataType.STRING),
                new Field("Pos", DataType.INT), new Field("C", DataType.STRING),
                new Field("a", DataType.STRING)));
        MemoryDataSource a = new MemoryDataSource(ls, List.of(RecordBatch.of(ls,
                List.of((ColumnVector) new StringColumn(new String[]{"chr1", "chr1"}),
                        new IntColumn(new int[]{100, 300}),
                        new StringColumn(new String[]{"a1", "a3"}),
                        new IntColumn(new int[]{1, 3})), 2)));
        MemoryDataSource b = new MemoryDataSource(rs, List.of(RecordBatch.of(rs,
                List.of((ColumnVector) new StringColumn(new String[]{"chr1"}),
                        new IntColumn(new int[]{200}),
                        new StringColumn(new String[]{"c2"}),
                        new StringColumn(new String[]{"r2"})), 1)));
        ExecutionContext ctx = new ExecutionContext() {
            public Path projectRoot() { return Paths.get("."); }
            public int parallelism() { return 1; }
            public String queryId() { return "t"; }
            public DataSource open(String path) { return path.equals("a") ? a : b; }
        };
        assertEquals(List.of("chr1\t100\ta1\t1\t", "chr1\t200\tr2\t\tc2", "chr1\t300\ta3\t3\t"),
                run(ctx, "gor a | merge -u b"));
        assertEquals(List.of("chr1\t100\ta1\t1\tNA\tL", "chr1\t200\tr2\tNA\tc2\tR",
                "chr1\t300\ta3\t3\tNA\tL"), run(ctx, "gor a | merge -s -e NA b"));
        assertEquals(List.of("chr1\t100\ta1", "chr1\t200\tr2", "chr1\t300\ta3"),
                run(ctx, "gor a | merge -i b"));
        var logical = new QueryParser(ctx).parse("gor a | merge -s -i b");
        assertEquals(List.of("Chrom", "Pos", "a", "Source"),
                logical.schema().fields().stream().map(Field::name).toList());
    }

    /**
     * A MERGE gornew cannot answer as old gorpipe does is left to old gorpipe: an unknown or
     * repeated option, a quoted -e, a second -c, -c on Chrom or Pos, a name not in the left input, or one the right input holds
     * at another place — old gorpipe compares the right row's cell at the left column's place.
     * Old gorpipe is not here, so they are refused rather than run differently.
     */
    @Test
    public void mergesGornewDoesNotRunAreLeftToOldGorpipe() {
        Schema ab = Schema.ordered(List.of(new Field("Chrom", DataType.STRING),
                new Field("Pos", DataType.INT), new Field("Name", DataType.STRING),
                new Field("Num", DataType.INT)));
        Schema swapped = Schema.ordered(List.of(new Field("Chrom", DataType.STRING),
                new Field("Pos", DataType.INT), new Field("Num", DataType.INT),
                new Field("Name", DataType.STRING)));
        MemoryDataSource a = new MemoryDataSource(ab, List.of());
        MemoryDataSource s = new MemoryDataSource(swapped, List.of());
        ExecutionContext ctx = new ExecutionContext() {
            public Path projectRoot() { return Paths.get("."); }
            public int parallelism() { return 1; }
            public String queryId() { return "t"; }
            public DataSource open(String path) { return path.equals("s") ? s : a; }
        };
        for (String q : List.of("gor a | merge -x a", "gor a | merge -s -s a", "gor a | merge -e 'x' a",
                "gor a | merge -c Name -c Num a", "gor a | merge -c Pos a", "gor a | merge -c Chrom a",
                "gor a | merge -c Other a", "gor a | merge -c Name s")) {
            try {
                run(ctx, q);
                org.junit.Assert.fail(q + " ran natively");
            } catch (IllegalArgumentException expected) {
                org.junit.Assert.assertTrue(q + ": " + expected.getMessage(),
                        expected.getMessage().contains("implemented natively"));
            }
        }
        // Names are matched as old gorpipe matches them, whatever their case.
        assertEquals(List.of(), run(ctx, "gor a | merge -c name:n a"));
    }

    private static List<String> run(ExecutionContext ctx, String query) {
        var logical = new QueryParser(ctx).parse(query);
        var optimized = Optimizer.defaults().optimize(logical);
        PhysicalPlan physical = new QueryPlanner().plan(optimized);
        List<String> out = new ArrayList<>();
        try (CloseableBatchIterator it = physical.execute(ctx)) {
            while (it.hasNext()) {
                RecordBatch b = it.next();
                for (int r = 0; r < b.rowCount(); r++) {
                    StringBuilder sb = new StringBuilder();
                    for (int c = 0; c < b.schema().size(); c++) {
                        if (c > 0) sb.append('\t');
                        if (!b.column(c).isNull(r)) sb.append(b.column(c).getString(r));
                    }
                    out.add(sb.toString());
                }
            }
        }
        return out;
    }
}
