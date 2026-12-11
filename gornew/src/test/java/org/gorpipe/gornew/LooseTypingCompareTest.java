package org.gorpipe.gornew;

import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.DataSource;
import org.gorpipe.gornew.api.ExecutionContext;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.optimizer.Optimizer;
import org.gorpipe.gornew.parser.QueryParser;
import org.gorpipe.gornew.physical.PhysicalPlan;
import org.gorpipe.gornew.planner.QueryPlanner;
import org.gorpipe.gornew.sources.GorFileDataSource;
import org.junit.After;
import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;

/**
 * A .gor file with no ##types pragma types every column but Pos as STRING. Comparing such a column
 * against a number used to fall back to String.compareTo, so "10" > "5" was false and the query
 * silently returned the wrong rows. A numeric operand means a numeric comparison.
 */
public class LooseTypingCompareTest {

    private Path gor;

    @After
    public void tearDown() throws Exception {
        if (gor != null) Files.deleteIfExists(gor);
    }

    private void writeUntyped() throws Exception {
        gor = Files.createTempFile("loose-", ".gor");
        Files.writeString(gor, String.join("\n",
                "#Chrom\tPos\tDepth\tRef",
                "chr1\t100\t10\tA",
                "chr1\t200\t5\tC",
                "chr1\t300\t9\tG",
                "chr1\t400\t100\tT") + "\n");
    }

    @Test
    public void stringTypedColumnComparesNumericallyAgainstNumber() throws Exception {
        writeUntyped();
        List<String> rows = run("gor x.gor | where Depth > 5 | select Pos");
        assertEquals(List.of("100", "300", "400"), rows);
    }

    @Test
    public void stringTypedColumnComparesNumericallyForLessThan() throws Exception {
        writeUntyped();
        List<String> rows = run("gor x.gor | where Depth < 10 | select Pos");
        assertEquals(List.of("200", "300"), rows);
    }

    @Test
    public void stringTypedColumnEqualityAgainstNumber() throws Exception {
        writeUntyped();
        List<String> rows = run("gor x.gor | where Depth = 100 | select Pos");
        assertEquals(List.of("400"), rows);
    }

    @Test
    public void nonNumericTextComparedToNumberFallsBackToStringCompare() throws Exception {
        writeUntyped();
        // Ref holds letters; comparing it to a number must not throw, it just matches nothing here.
        List<String> rows = run("gor x.gor | where Ref = 5 | select Pos");
        assertEquals(List.of(), rows);
    }

    @Test
    public void stringToStringComparisonStaysLexicographic() throws Exception {
        writeUntyped();
        List<String> rows = run("gor x.gor | where Ref = 'C' | select Pos");
        assertEquals(List.of("200"), rows);
    }

    // --- helpers ---

    private List<String> run(String query) {
        DataSource source = new GorFileDataSource(gor);
        ExecutionContext ctx = new ExecutionContext() {
            public Path projectRoot() { return Paths.get("."); }
            public int parallelism() { return 1; }
            public String queryId() { return "loose"; }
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
