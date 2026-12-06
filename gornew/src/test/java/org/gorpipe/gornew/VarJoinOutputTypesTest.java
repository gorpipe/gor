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
import org.gorpipe.gornew.planner.QueryPlanner;
import org.gorpipe.gornew.sources.MemoryDataSource;
import org.junit.Test;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Regression tests for the VARJOIN output builder. It emitted every non-INT column as a
 * StringColumn regardless of the declared schema type, and never marked a missing value null —
 * so a DOUBLE column arrived as text and an absent value arrived as a non-null empty string,
 * which blows up in any downstream operator that trusts the schema and calls getDouble.
 */
public class VarJoinOutputTypesTest {

    private static final Schema LEFT = Schema.ordered(List.of(
            new Field("Chrom", DataType.STRING),
            new Field("Pos", DataType.INT),
            new Field("Ref", DataType.STRING),
            new Field("Alt", DataType.STRING),
            new Field("Val", DataType.STRING)));

    /** Right side carries a DOUBLE and a LONG column, and a null in each. */
    private static final Schema RIGHT = Schema.ordered(List.of(
            new Field("Chrom", DataType.STRING),
            new Field("Pos", DataType.INT),
            new Field("Ref", DataType.STRING),
            new Field("Alt", DataType.STRING),
            new Field("Score", DataType.DOUBLE),
            new Field("Count", DataType.LONG)));

    private static MemoryDataSource leftSrc() {
        return new MemoryDataSource(LEFT, List.of(RecordBatch.of(LEFT,
                List.of((ColumnVector) new StringColumn(new String[]{"chr1", "chr1"}),
                        new IntColumn(new int[]{100, 200}),
                        new StringColumn(new String[]{"A", "G"}),
                        new StringColumn(new String[]{"C", "T"}),
                        new StringColumn(new String[]{"A", "B"})),
                2)));
    }

    private static MemoryDataSource rightSrc() {
        NullBitmap scoreNulls = new NullBitmap(2);
        scoreNulls.setNull(1); // second right row has no Score
        NullBitmap countNulls = new NullBitmap(2);
        countNulls.setNull(1);
        return new MemoryDataSource(RIGHT, List.of(RecordBatch.of(RIGHT,
                List.of((ColumnVector) new StringColumn(new String[]{"chr1", "chr1"}),
                        new IntColumn(new int[]{100, 200}),
                        new StringColumn(new String[]{"A", "G"}),
                        new StringColumn(new String[]{"C", "T"}),
                        new DoubleColumn(new double[]{1.5, 0.0}, scoreNulls),
                        new DoubleColumn(new double[]{42, 0}, countNulls)),
                2)));
    }

    @Test
    public void doubleAndLongColumnsKeepTheirTypeAndNullity() {
        List<RecordBatch> batches = runVarJoin();
        assertEquals(1, batches.size());
        RecordBatch b = batches.get(0);
        assertEquals(2, b.rowCount());

        int scoreIdx = b.schema().indexOf("Score");
        int countIdx = b.schema().indexOf("Count");
        assertTrue("Score should be in the output schema", scoreIdx >= 0);
        assertEquals(DataType.DOUBLE, b.schema().field(scoreIdx).type());
        assertEquals(DataType.LONG, b.schema().field(countIdx).type());

        // A declared DOUBLE column must arrive as a numeric column, not as text.
        assertTrue("Score column should be a DoubleColumn, was " + b.column(scoreIdx).getClass().getSimpleName(),
                b.column(scoreIdx) instanceof DoubleColumn);

        assertFalse(b.column(scoreIdx).isNull(0));
        assertEquals(1.5, b.column(scoreIdx).getDouble(0), 1e-9);
        assertEquals(42.0, b.column(countIdx).getDouble(0), 1e-9);

        // The right row matched by the second left row has no Score/Count — that must read null,
        // not an empty string that getDouble then chokes on.
        assertTrue(b.column(scoreIdx).isNull(1));
        assertTrue(b.column(countIdx).isNull(1));
    }

    /**
     * Right rows on a chromosome the left side has already passed can never match: they are
     * sought past, not kept.
     */
    @Test
    public void rightRowsOnEarlierChromosomesDoNotAffectResults() {
        Schema left = LEFT;
        // Left starts on chr2; every chr1 right row is behind it.
        MemoryDataSource leftS = new MemoryDataSource(left, List.of(RecordBatch.of(left,
                List.of((ColumnVector) new StringColumn(new String[]{"chr2", "chr2"}),
                        new IntColumn(new int[]{100, 300}),
                        new StringColumn(new String[]{"T", "G"}),
                        new StringColumn(new String[]{"C", "A"}),
                        new StringColumn(new String[]{"A", "B"})),
                2)));

        Schema right = Schema.ordered(List.of(
                new Field("Chrom", DataType.STRING),
                new Field("Pos", DataType.INT),
                new Field("Ref", DataType.STRING),
                new Field("Alt", DataType.STRING)));
        String[] rChrom = {"chr1", "chr1", "chr1", "chr2", "chr2"};
        int[] rPos = {10, 20, 30, 100, 300};
        String[] rRef = {"A", "A", "A", "T", "G"};
        String[] rAlt = {"C", "C", "C", "C", "A"};
        MemoryDataSource rightS = new MemoryDataSource(right, List.of(RecordBatch.of(right,
                List.of((ColumnVector) new StringColumn(rChrom), new IntColumn(rPos),
                        new StringColumn(rRef), new StringColumn(rAlt)),
                5)));

        List<String> rows = new ArrayList<>();
        for (RecordBatch b : run(leftS, rightS, "gor L | varjoin R")) {
            for (int r = 0; r < b.rowCount(); r++) {
                StringBuilder sb = new StringBuilder();
                for (int c = 0; c < b.schema().size(); c++) {
                    if (c > 0) sb.append('\t');
                    if (!b.column(c).isNull(r)) sb.append(b.column(c).getString(r));
                }
                rows.add(sb.toString());
            }
        }
        assertEquals(2, rows.size());
        assertEquals("chr2\t100\tT\tC\tA\t100\tT\tC", rows.get(0));
        assertEquals("chr2\t300\tG\tA\tB\t300\tG\tA", rows.get(1));
    }

    // --- helpers ---

    private static List<RecordBatch> runVarJoin() {
        return run(leftSrc(), rightSrc(), "gor L | varjoin R");
    }

    private static List<RecordBatch> run(DataSource left, DataSource right, String query) {
        ExecutionContext ctx = new ExecutionContext() {
            public Path projectRoot() { return Paths.get("."); }
            public int parallelism() { return 1; }
            public String queryId() { return "varjoin-types"; }
            public DataSource open(String p) { return p.equals("L") ? left : right; }
        };
        var logical = new QueryParser(ctx).parse(query);
        var physical = new QueryPlanner().plan(Optimizer.defaults().optimize(logical));
        List<RecordBatch> out = new ArrayList<>();
        try (CloseableBatchIterator it = physical.execute(ctx)) {
            while (it.hasNext()) out.add(it.next());
        }
        return out;
    }
}
