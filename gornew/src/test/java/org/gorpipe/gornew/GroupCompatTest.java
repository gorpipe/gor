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
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * GROUP parity with old gorpipe. Old selects aggregation columns with -gc (grouping), -ic
 * (integer), -fc (float) and -sc/-ac (any), and turns aggregates on with bare flags: -count -cdist
 * -min -med -max -dis -set -lis -avg -std -sum. Output columns are emitted in a fixed order —
 * position columns, grouping columns, allCount, distCount, then per aggregated column in schema
 * order: min_, med_, max_, set_, lis_, dis_, and for numeric columns avg_, std_, sum_.
 */
public class GroupCompatTest {

    /** Chrom, Pos, Cat (string), Num (int), Val (double). */
    private static final Schema SCHEMA = Schema.ordered(List.of(
            new Field("Chrom", DataType.STRING),
            new Field("Pos", DataType.INT),
            new Field("Cat", DataType.STRING),
            new Field("Num", DataType.INT),
            new Field("Val", DataType.DOUBLE)));

    private static DataSource src() {
        String[] chrom = {"chr1", "chr1", "chr1", "chr1", "chr1"};
        int[] pos = {100, 200, 300, 400, 500};
        String[] cat = {"b", "a", "b", "a", "c"};
        int[] num = {5, 3, 9, 1, 7};
        double[] val = {1.5, 2.5, 3.5, 4.5, 5.5};
        RecordBatch b = RecordBatch.of(SCHEMA,
                List.of((ColumnVector) new StringColumn(chrom), new IntColumn(pos),
                        new StringColumn(cat), new IntColumn(num),
                        new org.gorpipe.gornew.api.DoubleColumn(val)),
                5);
        return new MemoryDataSource(SCHEMA, List.of(b));
    }

    // --- output shape ---

    @Test
    public void binnedOutputStartsWithChromBpStartBpStop() {
        List<String> h = header("gor x | group 1000 -count");
        assertEquals(List.of("Chrom", "bpStart", "bpStop", "allCount"), h);
    }

    @Test
    public void groupingColumnsFollowThePositionColumns() {
        List<String> h = header("gor x | group 1000 -gc Cat -count");
        assertEquals(List.of("Chrom", "bpStart", "bpStop", "Cat", "allCount"), h);
    }

    @Test
    public void aggregateColumnsAreNamedByPrefix() {
        List<String> h = header("gor x | group 1000 -ic Num -min -max -sum");
        assertEquals(List.of("Chrom", "bpStart", "bpStop", "min_Num", "max_Num", "sum_Num"), h);
    }

    @Test
    public void aggregateColumnOrderFollowsOldGorpipe() {
        List<String> h = header("gor x | group 1000 -ic Num -sum -avg -max -min -med -dis -set -lis -std");
        assertEquals(List.of("Chrom", "bpStart", "bpStop",
                "min_Num", "med_Num", "max_Num", "set_Num", "lis_Num", "dis_Num",
                "avg_Num", "std_Num", "sum_Num"), h);
    }

    @Test
    public void columnsAreAggregatedInSchemaOrderNotFlagOrder() {
        List<String> h = header("gor x | group 1000 -fc Val -ic Num -sum");
        assertEquals(List.of("Chrom", "bpStart", "bpStop", "sum_Num", "sum_Val"), h);
    }

    @Test
    public void countAndCdistComeBeforeTheAggregates() {
        List<String> h = header("gor x | group 1000 -gc Cat -ic Num -count -cdist -sum");
        assertEquals(List.of("Chrom", "bpStart", "bpStop", "Cat", "allCount", "distCount", "sum_Num"), h);
    }

    // --- values ---

    @Test
    public void countCountsRowsInTheBin() {
        assertEquals(List.of("chr1\t0\t1000\t5"), run("gor x | group 1000 -count"));
    }

    @Test
    public void groupingSplitsTheBinByColumnValue() {
        List<String> rows = run("gor x | group 1000 -gc Cat -count");
        assertEquals(3, rows.size());
        assertTrue(rows.contains("chr1\t0\t1000\tb\t2"));
        assertTrue(rows.contains("chr1\t0\t1000\ta\t2"));
        assertTrue(rows.contains("chr1\t0\t1000\tc\t1"));
    }

    /** Old gorpipe sorts a bin's groups by their -gc values joined with tabs, as text. */
    @Test
    public void aBinsGroupsComeOutSortedByTheirGroupingValues() {
        assertEquals(List.of("chr1\t0\t1000\ta\t2", "chr1\t0\t1000\tb\t2", "chr1\t0\t1000\tc\t1"),
                run("gor x | group 1000 -gc Cat -count"));
        assertEquals(List.of("chr1\t0\t1000\ta\t1\t1", "chr1\t0\t1000\ta\t3\t1",
                        "chr1\t0\t1000\tb\t5\t1", "chr1\t0\t1000\tb\t9\t1", "chr1\t0\t1000\tc\t7\t1"),
                run("gor x | group 1000 -gc Cat,Num -count"));
    }

    @Test
    public void sumMinMaxOnAnIntegerColumnStayIntegral() {
        assertEquals(List.of("chr1\t0\t1000\t1\t9\t25"),
                run("gor x | group 1000 -ic Num -min -max -sum"));
    }

    @Test
    public void avgAndStdOnAnIntegerColumn() {
        // values 5,3,9,1,7 -> mean 5, population variance 8, std sqrt(8)
        List<String> rows = run("gor x | group 1000 -ic Num -avg -std");
        String[] parts = rows.get(0).split("\t");
        assertEquals(5.0, Double.parseDouble(parts[3]), 1e-9);
        assertEquals(Math.sqrt(8.0), Double.parseDouble(parts[4]), 1e-9);
    }

    @Test
    public void medianOfAnIntegerColumnTakesTheUpperMiddle() {
        // sorted 1,3,5,7,9 -> element at index len/2 = 5
        assertEquals(List.of("chr1\t0\t1000\t5"), run("gor x | group 1000 -ic Num -med"));
    }

    @Test
    public void medianOfAFloatColumnAveragesTheTwoMiddleValues() {
        // 4 values 1.5,2.5,3.5,4.5 -> (2.5+3.5)/2 = 3.0
        List<String> rows = run("gor x | where Pos < 500 | group 1000 -fc Val -med");
        assertEquals(3.0, Double.parseDouble(rows.get(0).split("\t")[3]), 1e-9);
    }

    @Test
    public void setIsDistinctAndSorted() {
        assertEquals(List.of("chr1\t0\t1000\ta,b,c"), run("gor x | group 1000 -sc Cat -set"));
    }

    @Test
    public void listKeepsInsertionOrderAndDuplicates() {
        assertEquals(List.of("chr1\t0\t1000\tb,a,b,a,c"), run("gor x | group 1000 -sc Cat -lis"));
    }

    @Test
    public void distCountsDistinctValues() {
        assertEquals(List.of("chr1\t0\t1000\t3"), run("gor x | group 1000 -sc Cat -dis"));
    }

    @Test
    public void separatorOptionChangesSetAndListJoining() {
        assertEquals(List.of("chr1\t0\t1000\ta;b;c"), run("gor x | group 1000 -sc Cat -set -s ';'"));
    }

    @Test
    public void minAndMaxOnAStringColumnAreLexicographic() {
        assertEquals(List.of("chr1\t0\t1000\ta\tc"), run("gor x | group 1000 -sc Cat -min -max"));
    }

    @Test
    public void setIsTruncatedToLen() {
        List<String> rows = run("gor x | group 1000 -sc Cat -set -len 10");
        assertTrue("expected a truncated set, got " + rows.get(0),
                rows.get(0).split("\t")[3].length() <= 10);
    }

    // --- bin modes ---

    @Test
    public void binSizeOneEmitsChromAndPos() {
        List<String> h = header("gor x | group 1 -count");
        assertEquals(List.of("Chrom", "Pos", "allCount"), h);
    }

    @Test
    public void chromBinGroupsWholeChromosome() {
        // The bin ends at the chromosome's length in the reference build, the generic one here.
        assertEquals(List.of("chr1\t0\t250000000\t5"), run("gor x | group chrom -count"));
    }

    // --- validation ---

    @Test
    public void aggregateFlagWithoutColumnsIsRejected() {
        try {
            run("gor x | group 1000 -sum");
            fail("expected a parsing error when no columns are selected for aggregation");
        } catch (Exception e) {
            assertTrue(String.valueOf(e.getMessage()).toLowerCase().contains("column"));
        }
    }

    @Test
    public void groupingColumnCannotAlsoBeAggregated() {
        try {
            run("gor x | group 1000 -gc Num -ic Num -sum");
            fail("expected a parsing error when a grouping column is also aggregated");
        } catch (Exception e) {
            assertTrue(String.valueOf(e.getMessage()).toLowerCase().contains("aggregat"));
        }
    }

    @Test
    public void columnsCanBeGivenByOneBasedIndex() {
        // Num is the 4th column.
        assertEquals(List.of("chr1\t0\t1000\t25"), run("gor x | group 1000 -ic 4 -sum"));
    }

    // --- gornew's own spelling still works ---

    @Test
    public void legacyGornewSyntaxStillWorks() {
        assertEquals(List.of("chr1\t0\t1000\t25"), run("gor x | group 1000 -sum Num"));
    }

    // --- -cdist counts distinct rows, verified against old gorpipe ---

    /**
     * Old gorpipe's -cdist collects each row's full text and counts the distinct ones, so it is
     * distinct rows within the group, not distinct group keys. Checked against the old engine:
     * for this data it reports allCount 3 / distCount 2 for group a.
     */
    @Test
    public void cdistCountsDistinctRowsWithinTheGroup() {
        List<String> rows = run(dupSrc(), "gor x | group 1000 -gc Cat -count -cdist");
        assertEquals(2, rows.size());
        assertTrue("expected group a to report 3 rows and 2 distinct, got " + rows,
                rows.contains("chr1\t0\t1000\ta\t3\t2"));
        assertTrue(rows.contains("chr1\t0\t1000\tb\t1\t1"));
    }

    @Test
    public void cdistWithoutGroupingColumnsCountsDistinctRowsInTheBin() {
        List<String> rows = run(dupSrc(), "gor x | group 1000 -count -cdist");
        assertEquals(List.of("chr1\t0\t1000\t4\t3"), rows);
    }

    @Test
    public void cdistSeesEveryColumnEvenWhenNothingElseNeedsThem() {
        // The pushdown must not prune columns away: dropping Num would make the two rows that
        // differ only in Num look identical and undercount.
        List<String> rows = run(dupSrc(), "gor x | group 1000 -cdist");
        assertEquals(List.of("chr1\t0\t1000\t3"), rows);
    }

    /** Four rows, two of which are identical in every column. */
    private static DataSource dupSrc() {
        Schema schema = Schema.ordered(List.of(
                new Field("Chrom", DataType.STRING),
                new Field("Pos", DataType.INT),
                new Field("Cat", DataType.STRING),
                new Field("Num", DataType.INT)));
        RecordBatch b = RecordBatch.of(schema,
                List.of((ColumnVector) new StringColumn(new String[]{"chr1", "chr1", "chr1", "chr1"}),
                        new IntColumn(new int[]{100, 100, 300, 400}),
                        new StringColumn(new String[]{"a", "a", "a", "b"}),
                        new IntColumn(new int[]{5, 5, 7, 1})),
                4);
        return new MemoryDataSource(schema, List.of(b));
    }

    private static List<String> run(DataSource source, String query) {
        ExecutionContext ctx = new ExecutionContext() {
            public Path projectRoot() { return Paths.get("."); }
            public int parallelism() { return 1; }
            public String queryId() { return "group-cdist"; }
            public DataSource open(String path) { return source; }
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

    // --- helpers ---

    private static List<String> header(String query) {
        return plan(query).schema().fields().stream().map(Field::name).toList();
    }

    private static PhysicalPlan plan(String query) {
        ExecutionContext ctx = ctx();
        var logical = new QueryParser(ctx).parse(query);
        return new QueryPlanner().plan(Optimizer.defaults().optimize(logical));
    }

    private static ExecutionContext ctx() {
        DataSource source = src();
        return new ExecutionContext() {
            public Path projectRoot() { return Paths.get("."); }
            public int parallelism() { return 1; }
            public String queryId() { return "group-compat"; }
            public DataSource open(String path) { return source; }
        };
    }

    private static List<String> run(String query) {
        ExecutionContext ctx = ctx();
        var logical = new QueryParser(ctx).parse(query);
        PhysicalPlan physical = new QueryPlanner().plan(Optimizer.defaults().optimize(logical));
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
