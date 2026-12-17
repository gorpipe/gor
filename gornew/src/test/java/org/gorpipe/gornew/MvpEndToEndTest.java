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

public class MvpEndToEndTest {

    private ExecutionContext ctxFor(DataSource source) {
        return new ExecutionContext() {
            public Path projectRoot() { return Paths.get("."); }
            public int parallelism() { return 1; }
            public String queryId() { return "mvp"; }
            public DataSource open(String path) { return source; }
        };
    }

    @Test
    public void topLimitsRowCount() {
        var ctx = ctxFor(TestSources.sampleGor());
        List<String> rows = run(ctx, "gor sample.gor | top 3");
        assertEquals(3, rows.size());
    }

    @Test
    public void whereFiltersByChromosome() {
        var ctx = ctxFor(TestSources.sampleGor());
        List<String> rows = run(ctx, "gor sample.gor | where Chrom = 'chr1'");
        assertEquals(3, rows.size());
        for (String r : rows) {
            assertEquals("chr1", r.split("\t")[0]);
        }
    }

    @Test
    public void selectProjectsColumns() {
        var ctx = ctxFor(TestSources.sampleGor());
        List<String> rows = run(ctx, "gor sample.gor | select Chrom,Pos");
        for (String r : rows) {
            assertEquals(2, r.split("\t").length);
        }
    }

    @Test
    public void pipelineCombinesAll() {
        var ctx = ctxFor(TestSources.sampleGor());
        List<String> rows = run(ctx, "gor sample.gor | where Pos > 100 | top 2 | select Chrom,Pos");
        assertEquals(2, rows.size());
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
