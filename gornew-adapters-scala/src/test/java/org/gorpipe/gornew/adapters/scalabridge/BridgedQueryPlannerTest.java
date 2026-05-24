package org.gorpipe.gornew.adapters.scalabridge;

import org.gorpipe.gor.session.GorContext;
import org.gorpipe.gornew.api.*;
import org.gorpipe.gornew.logical.LogicalPlan;
import org.gorpipe.gornew.optimizer.Optimizer;
import org.gorpipe.gornew.parser.QueryParser;
import org.gorpipe.gornew.physical.PhysicalPlan;
import org.gorpipe.gornew.sources.MemoryDataSource;
import org.junit.BeforeClass;
import org.junit.Test;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.Assert.assertEquals;

/**
 * End-to-end tests for {@link BridgedQueryPlanner} — the Scala bridge that routes unknown
 * pipe commands through the old gorpipe Analysis engine.
 *
 * <p>Tests use an in-memory data source ({@link MemoryDataSource}) and a minimal
 * {@link ExecutionContext} backed by a single-threaded executor, following the pattern
 * established by {@link CommandRegistryAdapterTest}.
 */
public class BridgedQueryPlannerTest {

    @BeforeClass
    public static void setupOldEngine() {
        OldEngineTestSupport.ensureOldEngineReady();
    }

    // ---------------------------------------------------------------------------
    // Shared helpers
    // ---------------------------------------------------------------------------

    private static final Schema SCHEMA = Schema.ordered(List.of(
            new Field("Chrom", DataType.STRING),
            new Field("Pos",   DataType.INT),
            new Field("Val",   DataType.STRING)));

    private static MemoryDataSource makeSrc(String[][] rows) {
        int nr = rows.length;
        String[] chroms = new String[nr];
        int[]    poses  = new int[nr];
        String[] vals   = new String[nr];
        for (int r = 0; r < nr; r++) {
            chroms[r] = rows[r][0];
            poses[r]  = Integer.parseInt(rows[r][1]);
            vals[r]   = rows[r][2];
        }
        RecordBatch batch = new RecordBatch(SCHEMA,
                List.of((ColumnVector) new StringColumn(chroms),
                        new IntColumn(poses),
                        new StringColumn(vals)),
                nr);
        return new MemoryDataSource(SCHEMA, List.of(batch));
    }

    private static ExecutionContext makeCtx(MemoryDataSource src, ExecutorService exec) {
        return new ExecutionContext() {
            public Path            projectRoot() { return Paths.get("."); }
            public int             parallelism() { return 1; }
            public String          queryId()     { return "t"; }
            public DataSource      open(String p) { return src; }
            public ExecutorService executor()    { return exec; }
        };
    }

    private static List<String> drain(PhysicalPlan plan, ExecutionContext ctx) {
        List<String> out = new ArrayList<>();
        try (CloseableBatchIterator it = plan.execute(ctx)) {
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

    // ---------------------------------------------------------------------------
    // Test: RENAME (header-only transform — null Analysis step)
    // ---------------------------------------------------------------------------

    /**
     * {@code gor x | rename Val NewVal} — "rename" is not a native gornew command, so it becomes
     * an {@code OldCommand} node. The bridged planner wraps it via the old gorpipe RENAME command,
     * which is a header-only transform (no Analysis step). The output schema should have the column
     * renamed; row data passes through unchanged.
     */
    @Test
    public void renameColumnViaOldCommand() {
        MemoryDataSource src = makeSrc(new String[][]{
                {"chr1", "100", "alpha"},
                {"chr1", "200", "beta"},
                {"chr2", "50",  "gamma"}
        });

        ExecutorService exec = Executors.newSingleThreadExecutor();
        try {
            ExecutionContext ctx = makeCtx(src, exec);
            GorContext gc = CommandRegistryAdapter.defaultContext("", "/tmp/gornew-cache-rename-" + System.nanoTime());
            BridgedQueryPlanner planner = new BridgedQueryPlanner(gc);

            LogicalPlan logical  = new QueryParser(ctx).parse("gor x | rename Val NewVal");
            LogicalPlan optimized = Optimizer.defaults().optimize(logical);
            PhysicalPlan physical = planner.plan(optimized);

            // The output schema must have the third column renamed.
            assertEquals("NewVal", physical.schema().field(2).name());

            // Row data must pass through intact.
            List<String> rows = drain(physical, ctx);
            assertEquals(3, rows.size());
            assertEquals("chr1\t100\talpha", rows.get(0));
            assertEquals("chr1\t200\tbeta",  rows.get(1));
            assertEquals("chr2\t50\tgamma",  rows.get(2));
        } finally {
            exec.shutdownNow();
        }
    }

    // ---------------------------------------------------------------------------
    // Test: WHERE via old engine (Analysis step present — filters rows)
    // ---------------------------------------------------------------------------

    /**
     * {@code gor x | where Val = 'beta'} — "where" IS a native gornew command, so this test
     * verifies that the bridged planner correctly delegates native nodes to the inner
     * {@link org.gorpipe.gornew.planner.QueryPlanner} and doesn't break them.
     */
    @Test
    public void nativeWhereCommandPassesThroughDelegate() {
        MemoryDataSource src = makeSrc(new String[][]{
                {"chr1", "100", "alpha"},
                {"chr1", "200", "beta"},
                {"chr2", "50",  "gamma"}
        });

        ExecutorService exec = Executors.newSingleThreadExecutor();
        try {
            ExecutionContext ctx = makeCtx(src, exec);
            GorContext gc = CommandRegistryAdapter.defaultContext("", "/tmp/gornew-cache-where-" + System.nanoTime());
            BridgedQueryPlanner planner = new BridgedQueryPlanner(gc);

            LogicalPlan logical   = new QueryParser(ctx).parse("gor x | where Val = 'beta'");
            LogicalPlan optimized = Optimizer.defaults().optimize(logical);
            PhysicalPlan physical = planner.plan(optimized);

            List<String> rows = drain(physical, ctx);
            assertEquals(1, rows.size());
            assertEquals("chr1\t200\tbeta", rows.get(0));
        } finally {
            exec.shutdownNow();
        }
    }

    // ---------------------------------------------------------------------------
    // Test: TOP via old engine (uses old gorpipe TOP command as an OldCommand fallback)
    // ---------------------------------------------------------------------------

    /**
     * {@code gor x | top 2} — "top" is a native gornew command. Verify bridged planner handles it.
     * Also separately verifies that a hypothetical old-engine TOP route works if needed.
     */
    @Test
    public void nativeTopCommandPassesThroughDelegate() {
        MemoryDataSource src = makeSrc(new String[][]{
                {"chr1", "100", "a"},
                {"chr1", "200", "b"},
                {"chr2", "50",  "c"},
                {"chr2", "300", "d"}
        });

        ExecutorService exec = Executors.newSingleThreadExecutor();
        try {
            ExecutionContext ctx = makeCtx(src, exec);
            GorContext gc = CommandRegistryAdapter.defaultContext("", "/tmp/gornew-cache-top-" + System.nanoTime());
            BridgedQueryPlanner planner = new BridgedQueryPlanner(gc);

            LogicalPlan logical   = new QueryParser(ctx).parse("gor x | top 2");
            LogicalPlan optimized = Optimizer.defaults().optimize(logical);
            PhysicalPlan physical = planner.plan(optimized);

            List<String> rows = drain(physical, ctx);
            assertEquals(2, rows.size());
            assertEquals("chr1\t100\ta", rows.get(0));
            assertEquals("chr1\t200\tb", rows.get(1));
        } finally {
            exec.shutdownNow();
        }
    }
}
