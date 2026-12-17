package org.gorpipe.gornew;

import org.gorpipe.gornew.api.DataSource;
import org.gorpipe.gornew.api.ExecutionContext;
import org.gorpipe.gornew.optimizer.Optimizer;
import org.gorpipe.gornew.parser.QueryParser;
import org.gorpipe.gornew.physical.PhysicalPlan;
import org.gorpipe.gornew.planner.QueryPlanner;
import org.gorpipe.gornew.support.TestSources;
import org.junit.Test;

import java.nio.file.Path;
import java.nio.file.Paths;

import static org.junit.Assert.assertTrue;

public class PlannerTest {

    private final ExecutionContext ctx = new ExecutionContext() {
        public Path projectRoot() { return Paths.get("."); }
        public int parallelism() { return 1; }
        public String queryId() { return "test"; }
        public DataSource open(String path) { return TestSources.sampleGor(); }
    };

    @Test
    public void planAndExplain() {
        var logical = new QueryParser(ctx).parse("gor sample.gor | where pos > 100 | top 2 | select Chrom,Pos");
        var optimized = Optimizer.defaults().optimize(logical);
        PhysicalPlan physical = new QueryPlanner().plan(optimized);
        String explain = physical.explainTree();
        assertTrue("Plan should contain Projection: " + explain, explain.contains("ProjectionExec"));
        assertTrue("Plan should contain Limit: " + explain, explain.contains("LimitExec"));
        assertTrue("Plan should contain Selection or pushed filter: " + explain,
                explain.contains("SelectionExec") || explain.contains("filter="));
    }
}
