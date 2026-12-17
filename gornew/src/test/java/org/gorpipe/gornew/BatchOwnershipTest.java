package org.gorpipe.gornew;

import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.DataSource;
import org.gorpipe.gornew.api.ExecutionContext;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.RowModel;
import org.gorpipe.gornew.optimizer.Optimizer;
import org.gorpipe.gornew.parser.QueryParser;
import org.gorpipe.gornew.physical.PhysicalPlan;
import org.gorpipe.gornew.planner.QueryPlanner;
import org.gorpipe.gornew.sources.GorFileDataSource;
import org.gorpipe.gornew.support.TrackingRowModel;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.assertEquals;

/**
 * Every batch an operator is handed must be released exactly once.
 *
 * The heap model's close() is a no-op, so nothing here fails for lack of memory — this asserts the
 * ownership contract directly, which is the only way to get it right before Arrow makes a missed
 * release an actual leak.
 */
public class BatchOwnershipTest {

    private Path gor;

    @Before
    public void setUp() throws Exception {
        gor = Files.createTempFile("ownership-", ".gor");
        StringBuilder sb = new StringBuilder("#Chrom\tPos\tCat\tNum\n##types:S,I,S,I\n");
        // More than one batch worth of rows, so multi-batch paths are exercised too.
        for (int i = 1; i <= 2500; i++) {
            sb.append("chr1\t").append(i * 10).append('\t')
              .append((char) ('a' + (i % 3))).append('\t').append(i % 50).append('\n');
        }
        Files.writeString(gor, sb.toString());
    }

    @After
    public void tearDown() throws Exception {
        if (gor != null) Files.deleteIfExists(gor);
    }

    @Test
    public void scanReleasesEveryBatch() {
        assertNoLeak("gor x.gor");
    }

    @Test
    public void whereReleasesEveryBatch() {
        assertNoLeak("gor x.gor | where Num > 10");
    }

    @Test
    public void wherePassingEveryRowReleasesEveryBatch() {
        assertNoLeak("gor x.gor | where Num >= 0");
    }

    @Test
    public void selectReleasesEveryBatch() {
        assertNoLeak("gor x.gor | select Chrom,Pos");
    }

    @Test
    public void calcReleasesEveryBatch() {
        assertNoLeak("gor x.gor | calc Twice Num * 2");
    }

    @Test
    public void topReleasesEveryBatch() {
        assertNoLeak("gor x.gor | top 5");
    }

    @Test
    public void topSpanningABatchBoundaryReleasesEveryBatch() {
        assertNoLeak("gor x.gor | top 1500");
    }

    @Test
    public void groupReleasesEveryBatch() {
        assertNoLeak("gor x.gor | group 1000 -count");
    }

    @Test
    public void groupWithAggregatesReleasesEveryBatch() {
        assertNoLeak("gor x.gor | group 1000 -gc Cat -ic Num -sum -max");
    }

    @Test
    public void sortReleasesEveryBatch() {
        assertNoLeak("gor x.gor | sort genome");
    }

    @Test
    public void windowedSortReleasesEveryBatch() {
        assertNoLeak("gor x.gor | sort 100000");
    }

    @Test
    public void pipelineReleasesEveryBatch() {
        assertNoLeak("gor x.gor | where Num > 5 | calc Twice Num * 2 | select Chrom,Pos,Twice | top 100");
    }

    @Test
    public void mergeReleasesEveryBatch() {
        assertNoLeak("gor x.gor | merge " + gor);
    }

    @Test
    public void joinReleasesEveryBatch() {
        assertNoLeak("gor x.gor | join -snpsnp " + gor);
    }

    @Test
    public void varjoinReleasesEveryBatch() {
        assertNoLeak("gor x.gor | varjoin " + gor);
    }

    @Test
    public void atmaxReleasesEveryBatch() {
        assertNoLeak("gor x.gor | atmax 1000 Num");
    }

    @Test
    public void atmaxStoppedEarlyReleasesTheBatchesItHolds() {
        // A bin a row, so the first output batch fills with input still to read.
        assertNoLeak("gor x.gor | atmax 10 Num | top 3");
    }

    @Test
    public void multiplePartitionsReleaseEveryBatch() {
        assertNoLeak("pgor " + gor);
    }

    @Test
    public void writeReleasesEveryBatch() throws Exception {
        Path out = Files.createTempFile("ownership-out-", ".gor");
        try {
            assertNoLeak("gor x.gor | write " + out);
        } finally {
            Files.deleteIfExists(out);
        }
    }

    @Test
    public void rangeFilterReleasesEveryBatch() {
        assertNoLeak("gor x.gor -p chr1:1000-9000");
    }

    @Test
    public void rangeFilterUnderProjectionReleasesEveryBatch() {
        // The range needs Chrom and Pos even though the output drops them, so the scan is
        // widened and the extra columns trimmed off again — both sides must still balance.
        assertNoLeak("gor x.gor -p chr1:1000-9000 | select Cat");
    }

    @Test
    public void whereDroppingEveryRowReleasesEveryBatch() {
        // A batch filtered down to nothing is still an allocation and still has to be released.
        assertNoLeak("gor x.gor | where Num > 1000000");
    }

    @Test
    public void createBlockReleasesEveryBatch() {
        // A materialized CREATE drains its plan to a temp file; that drain owns its batches too.
        assertNoLeakScript("create c = gor x.gor | where Num > 10; gor [c] | group 1000 -count");
    }

    // --- helpers ---

    /** Same check for a script, which runs through ScriptExecutor rather than a bare plan. */
    private void assertNoLeakScript(String script) {
        TrackingRowModel model = new TrackingRowModel();
        try (org.gorpipe.gornew.execution.SimpleContext ctx =
                     new org.gorpipe.gornew.execution.SimpleContext(gor.getParent(), 1, "ownership")) {
            ctx.setRowModel(model);
            ctx.setVariable("src", gor.toString());
            new org.gorpipe.gornew.script.ScriptExecutor(ctx).run(
                    script.replace("x.gor", gor.toString()),
                    new org.gorpipe.gornew.execution.StdoutSink(
                            new java.io.PrintStream(java.io.OutputStream.nullOutputStream())));
        }
        assertEquals("batches left unreleased by '" + script + "', created at " + model.openSites(),
                0, model.openSites().size());
        assertEquals(model.openedTotal(), model.closedTotal());
    }

    private void assertNoLeak(String query) {
        TrackingRowModel model = new TrackingRowModel();
        DataSource source = new GorFileDataSource(gor);
        ExecutionContext ctx = new ExecutionContext() {
            public Path projectRoot() { return gor.getParent(); }
            public int parallelism() { return 1; }
            public String queryId() { return "ownership"; }
            public DataSource open(String path) { return source; }
            @Override public RowModel rowModel() { return model; }
        };

        var logical = new QueryParser(ctx).parse(query);
        PhysicalPlan physical = new QueryPlanner().plan(Optimizer.defaults().optimize(logical));
        try (CloseableBatchIterator it = physical.execute(ctx)) {
            while (it.hasNext()) {
                // The terminal consumer owns what it is handed.
                try (RecordBatch b = it.next()) {
                    for (int r = 0; r < b.rowCount(); r++) {
                        b.column(0).getString(r);
                    }
                }
            }
        }

        List<String> stillOpen = model.openSites();
        assertEquals("batches left unreleased by '" + query + "', created at " + stillOpen,
                0, stillOpen.size());
        assertEquals(model.openedTotal(), model.closedTotal());
    }
}
