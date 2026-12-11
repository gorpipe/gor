package org.gorpipe.gornew;

import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.DataSource;
import org.gorpipe.gornew.api.ExecutionContext;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.optimizer.Optimizer;
import org.gorpipe.gornew.parser.QueryParser;
import org.gorpipe.gornew.physical.PhysicalPlan;
import org.gorpipe.gornew.planner.QueryPlanner;
import org.gorpipe.gornew.support.TestSources;
import org.junit.Test;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;

/**
 * Regression tests for column pruning (ColumnPruningRule, formerly ProjectionPushdownRule). Column resolution is case-insensitive everywhere
 * else (Schema.indexOf), and a function argument is as much a column reference as a bare one —
 * the pushdown must agree, or it prunes a column the rest of the plan still reads and the planner
 * ends up indexing the batch with -1.
 */
public class ProjectionPushdownTest {

    @Test
    public void selectWithLowercaseColumnNamesKeepsThoseColumns() {
        List<String> rows = run("gor sample.gor | select chrom,pos");
        assertEquals(5, rows.size());
        assertEquals("chr1\t100", rows.get(0));
        for (String r : rows) {
            assertEquals(2, r.split("\t").length);
        }
    }

    @Test
    public void whereWithLowercaseColumnNameFilters() {
        List<String> rows = run("gor sample.gor | where chrom = 'chr1' | select Chrom,Pos");
        assertEquals(3, rows.size());
        for (String r : rows) {
            assertEquals("chr1", r.split("\t")[0]);
        }
    }

    @Test
    public void whereOnMixedCaseColumnKeepsColumnForThePredicate() {
        // The predicate reads Ref but the output does not; Ref must still survive the pushdown.
        List<String> rows = run("gor sample.gor | where rEf = 'A' | select Chrom,Pos");
        assertEquals(2, rows.size());
        assertEquals("chr1\t100", rows.get(0));
        assertEquals("chr2\t150", rows.get(1));
    }

    @Test
    public void functionArgumentInPredicateSurvivesPushdown() {
        // Ref appears only inside len(...), so a pushdown that ignores function arguments prunes it.
        List<String> rows = run("gor sample.gor | where len(Ref) = 1 | select Chrom,Pos");
        assertEquals(5, rows.size());
        for (String r : rows) {
            assertEquals(2, r.split("\t").length);
        }
    }

    @Test
    public void nestedFunctionArgumentInPredicateSurvivesPushdown() {
        List<String> rows = run("gor sample.gor | where upper(lower(Alt)) = 'G' | select Chrom,Pos");
        assertEquals(2, rows.size());
        assertEquals("chr1\t100", rows.get(0));
        assertEquals("chr2\t150", rows.get(1));
    }

    @Test
    public void functionArgumentCombinedWithComparisonSurvivesPushdown() {
        // Sample positions are 100, 200, 300, 50, 150 — three are above 100.
        List<String> rows = run("gor sample.gor | where len(Ref) = 1 and Pos > 100 | select Chrom,Pos");
        assertEquals(3, rows.size());
    }

    // --- helpers ---

    private static List<String> run(String query) {
        DataSource source = TestSources.sampleGor();
        ExecutionContext ctx = new ExecutionContext() {
            public Path projectRoot() { return Paths.get("."); }
            public int parallelism() { return 1; }
            public String queryId() { return "pushdown"; }
            public DataSource open(String path) { return source; }
        };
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
