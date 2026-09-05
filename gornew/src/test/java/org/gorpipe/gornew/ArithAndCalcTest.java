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

public class ArithAndCalcTest {

    private ExecutionContext ctxFor(DataSource source) {
        return new ExecutionContext() {
            public Path projectRoot() { return Paths.get("."); }
            public int parallelism() { return 1; }
            public String queryId() { return "test"; }
            public DataSource open(String path) { return source; }
        };
    }

    @Test
    public void calcWithArithmetic() {
        var ctx = ctxFor(TestSources.sampleGor());
        List<String> rows = run(ctx, "gor sample.gor | calc PosPlus Pos + 1 | top 1 | select Pos,PosPlus");
        assertEquals(1, rows.size());
        assertEquals("100\t101", rows.get(0));
    }

    @Test
    public void calcWithMulAndMod() {
        var ctx = ctxFor(TestSources.sampleGor());
        // Division always promotes to DOUBLE per GOR convention.
        List<String> rows = run(ctx, "gor sample.gor | calc Bin Pos / 100 * 100 | select Pos,Bin");
        assertEquals("100\t100.0", rows.get(0));
        assertEquals("200\t200.0", rows.get(1));
        assertEquals("300\t300.0", rows.get(2));
    }

    @Test
    public void whereUsingArithmetic() {
        var ctx = ctxFor(TestSources.sampleGor());
        List<String> rows = run(ctx, "gor sample.gor | where Pos % 200 = 0");
        assertEquals(1, rows.size());
        assertEquals("chr1\t200\tC\tT", rows.get(0));
    }

    @Test
    public void functionUpperAndLen() {
        var ctx = ctxFor(TestSources.sampleGor());
        List<String> rows = run(ctx, "gor sample.gor | calc RefU upper(Ref) | calc AltL len(Alt) | top 1 | select Ref,RefU,Alt,AltL");
        assertEquals("A\tA\tG\t1", rows.get(0));
    }

    @Test
    public void functionSubstr() {
        var ctx = ctxFor(TestSources.sampleGor());
        List<String> rows = run(ctx, "gor sample.gor | calc Prefix substr(Chrom, 0, 3) | top 1 | select Chrom,Prefix");
        assertEquals("chr1\tchr", rows.get(0));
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
