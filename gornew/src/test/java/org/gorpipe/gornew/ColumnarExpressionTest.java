package org.gorpipe.gornew;

import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataSource;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.DoubleColumn;
import org.gorpipe.gornew.api.ExecutionContext;
import org.gorpipe.gornew.api.Field;
import org.gorpipe.gornew.api.IntColumn;
import org.gorpipe.gornew.api.NullBitmap;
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
import java.util.Random;

import static org.junit.Assert.assertEquals;

/**
 * Comparison and arithmetic take a loop over the backing array when both operands are dense
 * columns of the right type, and the general row-at-a-time path otherwise.
 *
 * Two paths computing the same thing is exactly the shape that goes quietly wrong, so these run
 * the same data through both — a column with a null in it cannot take the fast path, which is the
 * lever the test uses — and require the answers to match. The fast path is also checked against
 * values worked out by hand, so that agreeing on the wrong answer still fails.
 */
public class ColumnarExpressionTest {

    private static final int ROWS = 500;

    @Test
    public void numericComparisonAgreesWithTheGeneralPath() {
        for (String op : List.of("=", "!=", "<", "<=", ">", ">=")) {
            List<String> fast = run(intSource(false), "gor x | where Count " + op + " 500");
            List<String> general = run(intSource(true), "gor x | where Count " + op + " 500");
            // The nullable source carries one extra row, last, whose Count is empty. The old
            // engine reads an empty integer as 0 (EmptyCellSemanticsTest checks that against it),
            // so that row survives exactly when 0 satisfies the comparison; the rows before it
            // are the same either way.
            boolean emptySurvives = switch (op) {
                case "!=", "<", "<=" -> true;
                default -> false;
            };
            assertEquals("op " + op, fast.size() + (emptySurvives ? 1 : 0), general.size());
            assertEquals("op " + op, fast, general.subList(0, fast.size()));
        }
    }

    @Test
    public void comparisonAgainstAColumnAgreesWithTheGeneralPath() {
        assertEquals(run(twoIntSource(false), "gor x | where A < B"),
                run(twoIntSource(true), "gor x | where A < B"));
    }

    @Test
    public void arithmeticOnTwoColumnsAgreesWithTheGeneralPath() {
        List<String> fast = lastCol(twoIntSource(false), "gor x | calc R A + B");
        List<String> general = lastCol(twoIntSource(true), "gor x | calc R A + B");
        assertEquals(fast, general.subList(0, fast.size()));
    }

    @Test
    public void doubleComparisonAgreesWithTheGeneralPath() {
        assertEquals(run(doubleSource(false), "gor x | where Val > 0.5"),
                run(doubleSource(true), "gor x | where Val > 0.5"));
    }

    @Test
    public void arithmeticAgreesWithTheGeneralPath() {
        for (String expr : List.of("Count * 2", "Count + 7", "Count - 3", "Count / 2")) {
            List<String> fast = lastCol(intSource(false), "gor x | calc R " + expr);
            List<String> general = lastCol(intSource(true), "gor x | calc R " + expr);
            // Calc keeps every row, so the nullable source's extra row is last; the rows they
            // share have to agree. Its Count is empty, read as the old engine reads it (checked
            // against it in EmptyCellSemanticsTest): integer arithmetic reads 0, so the row is
            // the expression's value at 0, while division reads doubles and an empty double is
            // NaN.
            assertEquals("expr " + expr, fast, general.subList(0, fast.size()));
            String expected = expr.contains("/") ? "NaN"
                    : lastCol(nullableInts(new int[]{0}, -1), "gor x | calc R " + expr).get(0);
            assertEquals("expr " + expr + " empty row", expected, general.get(general.size() - 1));
        }
    }

    @Test
    public void theFastPathComputesTheRightValues() {
        // Worked out here rather than by the other path, so agreement on a wrong answer fails.
        Schema schema = Schema.ordered(List.of(
                new Field("Chrom", DataType.STRING),
                new Field("Pos", DataType.INT),
                new Field("Count", DataType.INT)));
        RecordBatch batch = RecordBatch.of(schema,
                List.of((ColumnVector) new StringColumn(new String[]{"chr1", "chr1", "chr1"}),
                        new IntColumn(new int[]{10, 20, 30}),
                        new IntColumn(new int[]{499, 500, 501})),
                3);
        DataSource src = new MemoryDataSource(schema, List.of(batch));

        assertEquals(List.of("chr1\t30\t501"), run(src, "gor x | where Count > 500"));
        assertEquals(List.of("998", "1000", "1002"), lastCol(src, "gor x | calc R Count * 2"));
    }

    @Test
    public void anEmptyIntegerReadsAsZero() {
        // A null cell makes the column non-dense, so this is the general path. Integer arithmetic
        // reads an empty cell as 0, as the old engine's colAsInt does, so the result is 0 rather
        // than empty.
        assertEquals(List.of("2", "0", "6"),
                lastCol(nullableInts(new int[]{1, 0, 3}, 1), "gor x | calc R Count * 2"));
    }

    // --- helpers ---

    /**
     * Count holds 0..999 by a fixed seed. The nullable variant appends one further row whose
     * Count is null, which is what stops the column being dense and sends the expression down the
     * general path — the rows before it are identical, so the two can be compared.
     */
    private static DataSource intSource(boolean nullable) {
        Random rnd = new Random(42);
        int n = nullable ? ROWS + 1 : ROWS;
        int[] counts = new int[n];
        for (int i = 0; i < ROWS; i++) counts[i] = rnd.nextInt(1000);
        return nullableInts(counts, nullable ? ROWS : -1);
    }

    private static DataSource nullableInts(int[] counts, int nullRow) {
        int n = counts.length;
        Schema schema = Schema.ordered(List.of(
                new Field("Chrom", DataType.STRING),
                new Field("Pos", DataType.INT),
                new Field("Count", DataType.INT)));
        String[] chrom = new String[n];
        java.util.Arrays.fill(chrom, "chr1");
        int[] pos = new int[n];
        for (int i = 0; i < n; i++) pos[i] = (i + 1) * 10;
        NullBitmap nulls = new NullBitmap(n);
        if (nullRow >= 0) nulls.setNull(nullRow);
        RecordBatch batch = RecordBatch.of(schema,
                List.of((ColumnVector) new StringColumn(chrom), new IntColumn(pos),
                        new IntColumn(counts, nulls)),
                n);
        return new MemoryDataSource(schema, List.of(batch));
    }

    private static DataSource twoIntSource(boolean nullable) {
        Random rnd = new Random(7);
        int n = nullable ? ROWS + 1 : ROWS;
        Schema schema = Schema.ordered(List.of(
                new Field("Chrom", DataType.STRING),
                new Field("Pos", DataType.INT),
                new Field("A", DataType.INT),
                new Field("B", DataType.INT)));
        String[] chrom = new String[n];
        java.util.Arrays.fill(chrom, "chr1");
        int[] pos = new int[n];
        int[] a = new int[n];
        int[] b = new int[n];
        for (int i = 0; i < n; i++) {
            pos[i] = (i + 1) * 10;
            if (i < ROWS) {
                a[i] = rnd.nextInt(100);
                b[i] = rnd.nextInt(100);
            }
        }
        NullBitmap nulls = new NullBitmap(n);
        if (nullable) nulls.setNull(n - 1);
        RecordBatch batch = RecordBatch.of(schema,
                List.of((ColumnVector) new StringColumn(chrom), new IntColumn(pos),
                        new IntColumn(a), new IntColumn(b, nulls)),
                n);
        return new MemoryDataSource(schema, List.of(batch));
    }

    private static DataSource doubleSource(boolean nullable) {
        Random rnd = new Random(11);
        int n = nullable ? ROWS + 1 : ROWS;
        Schema schema = Schema.ordered(List.of(
                new Field("Chrom", DataType.STRING),
                new Field("Pos", DataType.INT),
                new Field("Val", DataType.DOUBLE)));
        String[] chrom = new String[n];
        java.util.Arrays.fill(chrom, "chr1");
        int[] pos = new int[n];
        double[] vals = new double[n];
        for (int i = 0; i < n; i++) {
            pos[i] = (i + 1) * 10;
            if (i < ROWS) vals[i] = rnd.nextDouble();
        }
        NullBitmap nulls = new NullBitmap(n);
        if (nullable) nulls.setNull(n - 1);
        RecordBatch batch = RecordBatch.of(schema,
                List.of((ColumnVector) new StringColumn(chrom), new IntColumn(pos),
                        new DoubleColumn(vals, nulls)),
                n);
        return new MemoryDataSource(schema, List.of(batch));
    }

    /** Every row rendered as TSV, minus any row whose key column was made null. */
    private static List<String> run(DataSource source, String query) {
        List<String> out = rows(source, query, -1);
        return out;
    }

    private static List<String> lastCol(DataSource source, String query) {
        return rows(source, query, Integer.MAX_VALUE);
    }

    private static List<String> rows(DataSource source, String query, int onlyCol) {
        ExecutionContext ctx = new ExecutionContext() {
            public Path projectRoot() { return Paths.get("."); }
            public int parallelism() { return 1; }
            public String queryId() { return "columnar"; }
            public DataSource open(String p) { return source; }
        };
        var logical = new QueryParser(ctx).parse(query);
        PhysicalPlan physical = new QueryPlanner().plan(Optimizer.defaults().optimize(logical));
        List<String> out = new ArrayList<>();
        StringBuilder sb = new StringBuilder();
        try (CloseableBatchIterator it = physical.execute(ctx)) {
            while (it.hasNext()) {
                try (RecordBatch b = it.next()) {
                    int ncols = b.schema().size();
                    for (int r = 0; r < b.rowCount(); r++) {
                        sb.setLength(0);
                        if (onlyCol == Integer.MAX_VALUE) {
                            b.column(ncols - 1).appendTo(sb, r);
                        } else {
                            for (int c = 0; c < ncols; c++) {
                                if (c > 0) sb.append('\t');
                                b.column(c).appendTo(sb, r);
                            }
                        }
                        out.add(sb.toString());
                    }
                }
            }
        }
        return out;
    }
}
