package org.gorpipe.gornew;

import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataSource;
import org.gorpipe.gornew.api.DataType;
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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * ATMAX/ATMIN as old gorpipe has them, for the form gornew implements: a numeric bin and a column.
 *
 * Each bin keeps its first row until a later one is strictly better, so of rows tied for the
 * extreme the first is kept. The value is read as a number; an empty cell is NaN, which is never
 * better and which nothing beats, so a bin whose first row is empty keeps it. Text that is not a
 * number is an error, as in old gorpipe without -s.
 */
public class AtExtremaSemanticsTest {

    @Test
    public void picksTheNumericMaxNotTheLexicographicOne() {
        // Lexicographically "9" > "10"; numerically it is the other way round.
        assertEquals(List.of("chr1\t30\t10"),
                run(intTarget(new int[]{10, 20, 30}, new int[]{2, 9, 10}, null),
                        "gor x | atmax 1000 Val"));
    }

    @Test
    public void picksTheNumericMin() {
        assertEquals(List.of("chr1\t10\t2"),
                run(intTarget(new int[]{10, 20, 30}, new int[]{2, 9, 10}, null),
                        "gor x | atmin 1000 Val"));
    }

    @Test
    public void keepsTheFirstOfTheRowsTiedForTheExtreme() {
        assertEquals(List.of("chr1\t20\t9"),
                run(intTarget(new int[]{10, 20, 30, 40}, new int[]{5, 9, 9, 1}, null),
                        "gor x | atmax 1000 Val"));
    }

    @Test
    public void aBinHoldsPositionsAfterItsStartUpToItsEnd() {
        // Position 1000 is the last of the first bin of 1000, 1001 the first of the second.
        assertEquals(List.of("chr1\t1000\t7", "chr1\t1001\t1"),
                run(intTarget(new int[]{10, 1000, 1001}, new int[]{3, 7, 1}, null),
                        "gor x | atmax 1000 Val"));
    }

    @Test
    public void aBinWhoseFirstRowIsEmptyKeepsIt() {
        NullBitmap nulls = new NullBitmap(3);
        nulls.setNull(0);
        assertEquals(List.of("chr1\t10\t"),
                run(intTarget(new int[]{10, 20, 30}, new int[]{0, 9, 3}, nulls),
                        "gor x | atmax 1000 Val"));
    }

    @Test
    public void perBinNotPerChromosome() {
        List<String> rows = run(intTarget(new int[]{10, 990, 1010, 1990}, new int[]{1, 7, 3, 8}, null),
                "gor x | atmax 1000 Val");
        assertEquals(2, rows.size());
        assertEquals("chr1\t990\t7", rows.get(0));
        assertEquals("chr1\t1990\t8", rows.get(1));
    }

    @Test
    public void anEmptyCellLaterInTheBinIsNeverBetter() {
        NullBitmap nulls = new NullBitmap(3);
        nulls.setNull(1);
        List<String> rows = run(intTarget(new int[]{10, 20, 30}, new int[]{9, 0, 3}, nulls),
                "gor x | atmax 1000 Val");
        assertEquals(1, rows.size());
        assertEquals("chr1\t10\t9", rows.get(0));
    }

    @Test
    public void allEmptyTargetsKeepTheFirstRow() {
        NullBitmap nulls = new NullBitmap(2);
        nulls.setNull(0);
        nulls.setNull(1);
        assertEquals(List.of("chr1\t10\t"),
                run(intTarget(new int[]{10, 20}, new int[]{0, 0}, nulls), "gor x | atmax 1000 Val"));
    }

    @Test
    public void stringTargetThatParsesIsComparedNumerically() {
        assertEquals(List.of("chr1\t30\t10"),
                run(stringTarget(new int[]{10, 20, 30}, new String[]{"2", "9", "10"}),
                        "gor x | atmax 1000 Val"));
    }

    @Test
    public void textThatIsNotANumberIsAnError() {
        RuntimeException e = org.junit.Assert.assertThrows(RuntimeException.class, () ->
                run(stringTarget(new int[]{10, 20, 30}, new String[]{"9", "abc", "10"}),
                        "gor x | atmax 1000 Val"));
        assertTrue(e.getMessage(), String.valueOf(e.getMessage()).contains("not a number"));
    }

    @Test
    public void spansChromosomes() {
        Schema schema = Schema.ordered(List.of(
                new Field("Chrom", DataType.STRING),
                new Field("Pos", DataType.INT),
                new Field("Val", DataType.INT)));
        RecordBatch b = RecordBatch.of(schema,
                List.of((ColumnVector) new StringColumn(new String[]{"chr1", "chr1", "chr2", "chr2"}),
                        new IntColumn(new int[]{10, 20, 10, 20}),
                        new IntColumn(new int[]{1, 5, 8, 2})),
                4);
        List<String> rows = run(new MemoryDataSource(schema, List.of(b)), "gor x | atmax 1000 Val");
        assertEquals(List.of("chr1\t20\t5", "chr2\t10\t8"), rows);
    }

    // --- helpers ---

    private static DataSource intTarget(int[] pos, int[] val, NullBitmap valNulls) {
        Schema schema = Schema.ordered(List.of(
                new Field("Chrom", DataType.STRING),
                new Field("Pos", DataType.INT),
                new Field("Val", DataType.INT)));
        String[] chrom = new String[pos.length];
        java.util.Arrays.fill(chrom, "chr1");
        IntColumn valCol = valNulls == null ? new IntColumn(val) : new IntColumn(val, valNulls);
        RecordBatch b = RecordBatch.of(schema,
                List.of((ColumnVector) new StringColumn(chrom), new IntColumn(pos), valCol),
                pos.length);
        return new MemoryDataSource(schema, List.of(b));
    }

    private static DataSource stringTarget(int[] pos, String[] val) {
        Schema schema = Schema.ordered(List.of(
                new Field("Chrom", DataType.STRING),
                new Field("Pos", DataType.INT),
                new Field("Val", DataType.STRING)));
        String[] chrom = new String[pos.length];
        java.util.Arrays.fill(chrom, "chr1");
        RecordBatch b = RecordBatch.of(schema,
                List.of((ColumnVector) new StringColumn(chrom), new IntColumn(pos),
                        new StringColumn(val)),
                pos.length);
        return new MemoryDataSource(schema, List.of(b));
    }

    private static List<String> run(DataSource source, String query) {
        ExecutionContext ctx = new ExecutionContext() {
            public Path projectRoot() { return Paths.get("."); }
            public int parallelism() { return 1; }
            public String queryId() { return "atx"; }
            public DataSource open(String p) { return source; }
        };
        var logical = new QueryParser(ctx).parse(query);
        PhysicalPlan physical = new QueryPlanner().plan(Optimizer.defaults().optimize(logical));
        List<String> out = new ArrayList<>();
        try (CloseableBatchIterator it = physical.execute(ctx)) {
            while (it.hasNext()) {
                try (RecordBatch b = it.next()) {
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
        }
        return out;
    }
}
