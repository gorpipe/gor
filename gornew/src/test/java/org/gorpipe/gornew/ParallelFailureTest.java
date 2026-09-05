package org.gorpipe.gornew;

import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataSource;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.ExecutionContext;
import org.gorpipe.gornew.api.Field;
import org.gorpipe.gornew.api.IntColumn;
import org.gorpipe.gornew.api.Partition;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.api.StringColumn;
import org.gorpipe.gornew.physical.PartitionedPlanExec;
import org.gorpipe.gornew.physical.PhysicalPlan;
import org.gorpipe.gornew.physical.ScanExec;
import org.junit.After;
import org.junit.Test;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Regression tests for the parallel drain failure path. A producer that hit an exception used to
 * put a bare POISON sentinel on its queue and return normally, so the consumer's
 * {@code future.get()} returned without throwing and the drain loop went back to blocking on a
 * queue nobody was feeding — a permanent hang. The failure must surface as an exception instead.
 *
 * Each test has a timeout so a regression fails the build rather than wedging the suite.
 */
public class ParallelFailureTest {

    private static final int TIMEOUT_MS = 15_000;

    private final ExecutorService exec = Executors.newFixedThreadPool(4);

    private static final Schema SCHEMA = Schema.ordered(List.of(
            new Field("Chrom", DataType.STRING),
            new Field("Pos", DataType.INT)));

    @After
    public void tearDown() {
        exec.shutdownNow();
    }

    @Test(timeout = TIMEOUT_MS)
    public void scanExecSurfacesFailureFromFirstPartition() {
        DataSource src = source(List.of(failingPartition("boom in p0"), okPartition("p1", 200)));
        ScanExec scan = new ScanExec(src, List.of(), SCHEMA);
        assertFailure(() -> drain(scan.execute(ctx())), "boom in p0");
    }

    @Test(timeout = TIMEOUT_MS)
    public void scanExecSurfacesFailureFromLaterPartition() {
        DataSource src = source(List.of(okPartition("p0", 100), failingPartition("boom in p1")));
        ScanExec scan = new ScanExec(src, List.of(), SCHEMA);
        assertFailure(() -> drain(scan.execute(ctx())), "boom in p1");
    }

    @Test(timeout = TIMEOUT_MS)
    public void scanExecSurfacesFailureRaisedDuringIteration() {
        // Fails on next() rather than on scan(), after one good batch has been queued.
        Partition p = new Partition() {
            public Schema schema() { return SCHEMA; }
            public CloseableBatchIterator scan(List<String> projection) {
                return new CloseableBatchIterator() {
                    int n = 0;
                    public boolean hasNext() { return n < 2; }
                    public RecordBatch next() {
                        if (n++ == 1) throw new IllegalStateException("boom mid-scan");
                        return batch("p0", 100);
                    }
                    public void close() {}
                };
            }
        };
        ScanExec scan = new ScanExec(source(List.of(p, okPartition("p1", 200))), List.of(), SCHEMA);
        assertFailure(() -> drain(scan.execute(ctx())), "boom mid-scan");
    }

    @Test(timeout = TIMEOUT_MS)
    public void partitionedPlanExecSurfacesFailureFromSubPlan() {
        PartitionedPlanExec plan = new PartitionedPlanExec(
                List.of(failingPlan("boom in sub-plan"), okPlan("p1", 200)), SCHEMA);
        assertFailure(() -> drain(plan.execute(ctx())), "boom in sub-plan");
    }

    @Test(timeout = TIMEOUT_MS)
    public void partitionedPlanExecSurfacesFailureFromLaterSubPlan() {
        PartitionedPlanExec plan = new PartitionedPlanExec(
                List.of(okPlan("p0", 100), failingPlan("boom in sub-plan 1")), SCHEMA);
        assertFailure(() -> drain(plan.execute(ctx())), "boom in sub-plan 1");
    }

    /**
     * The terminal marker must reach the consumer even when the queue is full at the moment the
     * producer finishes, otherwise the drain blocks forever on a queue nobody will feed again.
     * The queue holds 4 batches, so 32 single-row batches force the producer to finish while the
     * queue is full.
     */
    @Test(timeout = TIMEOUT_MS)
    public void scanExecCompletesWhenQueueIsFullAtEndOfPartition() {
        DataSource src = source(List.of(multiBatchPartition("p0", 32), multiBatchPartition("p1", 32)));
        ScanExec scan = new ScanExec(src, List.of(), SCHEMA);
        int rows = 0;
        try (CloseableBatchIterator it = scan.execute(ctx())) {
            while (it.hasNext()) rows += it.next().rowCount();
        }
        assertTrue("expected 64 rows, got " + rows, rows == 64);
    }

    // --- helpers ---

    private void assertFailure(Runnable r, String expectedMessageFragment) {
        try {
            r.run();
            fail("expected the partition failure to surface as an exception");
        } catch (Exception e) {
            String chain = chainMessages(e);
            assertTrue("exception chain did not mention '" + expectedMessageFragment + "': " + chain,
                    chain.contains(expectedMessageFragment));
        }
    }

    private static String chainMessages(Throwable t) {
        StringBuilder sb = new StringBuilder();
        for (Throwable c = t; c != null; c = c.getCause()) {
            sb.append(c).append(" | ");
            if (c.getCause() == c) break;
        }
        return sb.toString();
    }

    private static void drain(CloseableBatchIterator it) {
        try (CloseableBatchIterator scoped = it) {
            while (scoped.hasNext()) assertNotNull(scoped.next());
        }
    }

    private ExecutionContext ctx() {
        return new ExecutionContext() {
            public Path projectRoot() { return Paths.get("."); }
            public int parallelism() { return 4; }
            public String queryId() { return "t"; }
            public DataSource open(String p) { return null; }
            public ExecutorService executor() { return exec; }
        };
    }

    private static DataSource source(List<Partition> parts) {
        return new DataSource() {
            public Schema schema() { return SCHEMA; }
            public List<Partition> partitions() { return parts; }
        };
    }

    private static RecordBatch batch(String chr, int pos) {
        return new RecordBatch(SCHEMA,
                List.of((ColumnVector) new StringColumn(new String[]{chr}), new IntColumn(new int[]{pos})),
                1);
    }

    private static Partition okPartition(String chr, int pos) {
        return new Partition() {
            public Schema schema() { return SCHEMA; }
            public CloseableBatchIterator scan(List<String> projection) {
                return new CloseableBatchIterator() {
                    boolean done = false;
                    public boolean hasNext() { return !done; }
                    public RecordBatch next() { done = true; return batch(chr, pos); }
                    public void close() {}
                };
            }
        };
    }

    private static Partition multiBatchPartition(String chr, int batches) {
        return new Partition() {
            public Schema schema() { return SCHEMA; }
            public CloseableBatchIterator scan(List<String> projection) {
                return new CloseableBatchIterator() {
                    int n = 0;
                    public boolean hasNext() { return n < batches; }
                    public RecordBatch next() { return batch(chr, n++); }
                    public void close() {}
                };
            }
        };
    }

    private static Partition failingPartition(String message) {
        return new Partition() {
            public Schema schema() { return SCHEMA; }
            public CloseableBatchIterator scan(List<String> projection) {
                throw new IllegalStateException(message);
            }
        };
    }

    private static PhysicalPlan okPlan(String chr, int pos) {
        return new PhysicalPlan() {
            public Schema schema() { return SCHEMA; }
            public CloseableBatchIterator execute(ExecutionContext ctx) {
                return okPartition(chr, pos).scan(List.of());
            }
            public List<PhysicalPlan> children() { return List.of(); }
            public long rowsOut() { return 0; }
        };
    }

    private static PhysicalPlan failingPlan(String message) {
        return new PhysicalPlan() {
            public Schema schema() { return SCHEMA; }
            public CloseableBatchIterator execute(ExecutionContext ctx) {
                throw new IllegalStateException(message);
            }
            public List<PhysicalPlan> children() { return List.of(); }
            public long rowsOut() { return 0; }
        };
    }
}
