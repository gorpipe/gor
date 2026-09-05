package org.gorpipe.gornew;

import org.gorpipe.gornew.api.DataSource;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.ExecutionContext;
import org.gorpipe.gornew.api.SupportsFilterPushdown;
import org.gorpipe.gornew.dataframe.DataFrame;
import org.gorpipe.gornew.logical.LogicalPlan;
import org.gorpipe.gornew.logical.Projection;
import org.gorpipe.gornew.logical.Scan;
import org.gorpipe.gornew.logical.Selection;
import org.gorpipe.gornew.optimizer.Optimizer;
import org.gorpipe.gornew.optimizer.ProjectionPushdownRule;
import org.gorpipe.gornew.parser.QueryParser;
import org.gorpipe.gornew.support.TestSources;
import org.junit.Test;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class OptimizerTest {

    private final ExecutionContext ctx = new ExecutionContext() {
        public Path projectRoot() { return Paths.get("."); }
        public int parallelism() { return 1; }
        public String queryId() { return "test"; }
        public DataSource open(String path) { return TestSources.sampleGor(); }
    };

    @Test
    public void projectionPushdownNarrowsScan() {
        LogicalPlan plan = new QueryParser(ctx).parse("gor sample.gor | select Chrom,Pos");
        LogicalPlan out = new ProjectionPushdownRule().apply(plan);
        assertTrue(out instanceof Projection);
        Projection p = (Projection) out;
        Scan s = (Scan) p.input();
        assertEquals(List.of("Chrom", "Pos"), s.projection());
    }

    @Test
    public void predicatePushdownKeepsFilterWhenSourceDeclines() {
        // MemoryDataSource does not implement SupportsFilterPushdown → rule leaves Selection in place.
        LogicalPlan plan = new QueryParser(ctx).parse("gor sample.gor | where chrom = 'chr1'");
        LogicalPlan out = Optimizer.defaults().optimize(plan);
        assertTrue(out instanceof Selection);
    }

    @Test
    public void predicatePushdownUsesCapableSource() {
        DataSource source = new CapableSource();
        LogicalPlan plan = DataFrame.scan("cap", source).filter(DataFrame.eq(DataFrame.col("x"), DataFrame.lit("y"))).plan();
        LogicalPlan out = Optimizer.defaults().optimize(plan);
        assertTrue("Expected Scan at root after pushdown, got " + out, out instanceof Scan);
        assertEquals("(x = 'y')", ((Scan) out).pushedFilter());
    }

    static final class CapableSource implements DataSource, SupportsFilterPushdown {
        private final org.gorpipe.gornew.api.Schema schema = org.gorpipe.gornew.api.Schema.of(
                List.of(new org.gorpipe.gornew.api.Field("x", DataType.STRING)));
        String pushed;

        @Override
        public org.gorpipe.gornew.api.Schema schema() { return schema; }

        @Override
        public List<org.gorpipe.gornew.api.Partition> partitions() {
            return List.of();
        }

        @Override
        public boolean pushFilter(String gorWhereExpr) {
            pushed = gorWhereExpr;
            return true;
        }
    }
}
