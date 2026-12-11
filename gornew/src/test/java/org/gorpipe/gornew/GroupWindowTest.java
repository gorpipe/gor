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

public class GroupWindowTest {

    private ExecutionContext ctxFor(DataSource source) {
        return new ExecutionContext() {
            public Path projectRoot() { return Paths.get("."); }
            public int parallelism() { return 1; }
            public String queryId() { return "test"; }
            public DataSource open(String path) { return source; }
        };
    }

    @Test
    public void defaultGroupEmitsChrBinsOnly() {
        var ctx = ctxFor(TestSources.sampleGor());
        List<String> rows = run(ctx, "gor sample.gor | group 1000");
        // chr1 has positions 100,200,300 → all in bin [0,1000); chr2 has 50 and 150 → both in [0,1000).
        assertEquals(2, rows.size());
        assertEquals("chr1\t0\t1000", rows.get(0));
        assertEquals("chr2\t0\t1000", rows.get(1));
    }

    @Test
    public void countWithExplicitFlag() {
        var ctx = ctxFor(TestSources.sampleGor());
        List<String> rows = run(ctx, "gor sample.gor | group 1000 -count");
        assertEquals("chr1\t0\t1000\t3", rows.get(0));
        assertEquals("chr2\t0\t1000\t2", rows.get(1));
    }

    @Test
    public void smallerBinSeparatesRows() {
        var ctx = ctxFor(TestSources.sampleGor());
        List<String> rows = run(ctx, "gor sample.gor | group 100");
        // chr1 bins: 100,200,300 → 3 bins; chr2 bins: 0 (pos 50), 100 (pos 150) → 2 bins.
        assertEquals(5, rows.size());
    }

    @Test
    public void chromBinEmitsOneRowPerChromosome() {
        var ctx = ctxFor(TestSources.sampleGor());
        List<String> rows = run(ctx, "gor sample.gor | group chrom -count");
        assertEquals(2, rows.size());
        // A chromosome's bin ends at its length in the reference build: the generic one here.
        assertEquals("chr1\t0\t250000000\t3", rows.get(0));
        assertEquals("chr2\t0\t250000000\t2", rows.get(1));
    }

    @Test
    public void genomeBinEmitsSingleRow() {
        var ctx = ctxFor(TestSources.sampleGor());
        List<String> rows = run(ctx, "gor sample.gor | group genome -count");
        assertEquals(1, rows.size());
        assertEquals("chrA\t0\t1000000000\t5", rows.get(0));
    }

    @Test
    public void chromBinAggregatesPerChromosome() {
        var ctx = ctxFor(TestSources.sampleGor());
        List<String> rows = run(ctx, "gor sample.gor | group chrom -sum Pos -min Pos -max Pos");
        assertEquals(2, rows.size());
        String[] c1 = rows.get(0).split("\t");
        assertEquals("chr1", c1[0]);
        assertEquals("0", c1[1]);
        assertEquals("250000000", c1[2]);
        assertEquals("600", c1[3]);
        assertEquals("100", c1[4]);
        assertEquals("300", c1[5]);
        String[] c2 = rows.get(1).split("\t");
        assertEquals("chr2", c2[0]);
        assertEquals("200", c2[3]);
        assertEquals("50", c2[4]);
        assertEquals("150", c2[5]);
    }

    @Test
    public void genomeBinAggregatesAcrossAllChromosomes() {
        var ctx = ctxFor(TestSources.sampleGor());
        List<String> rows = run(ctx, "gor sample.gor | group genome -sum Pos -min Pos -max Pos");
        assertEquals(1, rows.size());
        String[] c = rows.get(0).split("\t");
        assertEquals("chrA", c[0]);
        assertEquals("0", c[1]);
        assertEquals("1000000000", c[2]);
        assertEquals("800", c[3]);
        assertEquals("50", c[4]);
        assertEquals("300", c[5]);
    }

    @Test
    public void groupWithSumMinMax() {
        var ctx = ctxFor(TestSources.sampleGor());
        List<String> rows = run(ctx, "gor sample.gor | group 1000 -count -sum Pos -min Pos -max Pos");
        assertEquals(2, rows.size());
        String[] c1 = rows.get(0).split("\t");
        assertEquals("chr1", c1[0]);
        assertEquals("0", c1[1]);
        assertEquals("1000", c1[2]);
        assertEquals("3", c1[3]);
        assertEquals("600", c1[4]);
        assertEquals("100", c1[5]);
        assertEquals("300", c1[6]);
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
