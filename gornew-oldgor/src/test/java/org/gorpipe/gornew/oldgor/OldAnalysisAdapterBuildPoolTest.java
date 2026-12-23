package org.gorpipe.gornew.oldgor;

import gorsat.Commands.Analysis;
import org.gorpipe.gor.model.Row;
import org.gorpipe.gor.model.RowBase;
import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataSource;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.ExecutionContext;
import org.gorpipe.gornew.api.Field;
import org.gorpipe.gornew.api.IntColumn;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.RowModel;
import org.gorpipe.gornew.api.RowModels;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.api.StringColumn;
import org.gorpipe.gornew.arrow.ArrowRowModel;
import org.gorpipe.gornew.physical.PhysicalPlan;
import org.gorpipe.gornew.physical.ScanExec;
import org.gorpipe.gornew.sources.MemoryDataSource;
import org.gorpipe.gornew.physical.SelectionVectorBatch;
import org.junit.Test;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Output batches of a bridged command are built on a shared pool while the command goes on with
 * the input: they must still come out in order, be released when the query stops early, and fail
 * as they would have failed built on the caller's thread.
 */
public class OldAnalysisAdapterBuildPoolTest {

    private static final Schema SCHEMA = Schema.ordered(List.of(
            new Field("Chrom", DataType.STRING),
            new Field("Pos", DataType.INT),
            new Field("Val", DataType.STRING)));

    private static final int BATCHES = 20;
    private static final int ROWS_PER_BATCH = 100;
    /** Small, so that a run of the command cuts many output batches and builds several at once. */
    private static final int OUT_BATCH = 7;

    private static List<RecordBatch> input() {
        List<RecordBatch> batches = new ArrayList<>();
        int pos = 1;
        for (int b = 0; b < BATCHES; b++) {
            String[] chr = new String[ROWS_PER_BATCH];
            int[] p = new int[ROWS_PER_BATCH];
            String[] val = new String[ROWS_PER_BATCH];
            for (int r = 0; r < ROWS_PER_BATCH; r++, pos++) {
                chr[r] = "chr1";
                p[r] = pos;
                val[r] = "v" + pos;
            }
            batches.add(RecordBatch.of(SCHEMA,
                    List.of((ColumnVector) new StringColumn(chr), new IntColumn(p), new StringColumn(val)),
                    ROWS_PER_BATCH));
        }
        return batches;
    }

    /**
     * Hands the first rows of each input batch on untouched, a run long enough to go on as a
     * selection of it, and rewrites the rest, so passed and built batches interleave.
     */
    private static Analysis mixed() {
        return new Analysis() {
            @Override
            public void process(Row r) {
                if (passed(r.pos)) {
                    nextProcessor().process(r);
                } else {
                    nextProcessor().process(new RowBase(r.chr + "\t" + r.pos + "\tnew" + r.pos));
                }
            }
        };
    }

    private static boolean passed(int pos) {
        return (pos - 1) % ROWS_PER_BATCH < OldAnalysisAdapter.MIN_PASSED_RUN;
    }

    private static List<String> expected() {
        List<String> out = new ArrayList<>();
        for (int pos = 1; pos <= BATCHES * ROWS_PER_BATCH; pos++) {
            out.add("chr1\t" + pos + "\t" + (passed(pos) ? "v" : "new") + pos);
        }
        return out;
    }

    @Test
    public void batchesBuiltOnThePoolComeOutInOrder() {
        for (String model : List.of("heap", "arrow", "line")) {
            withContext(model, ctx -> {
                OldAnalysisAdapter adapter = adapter(OldAnalysisAdapterBuildPoolTest::mixed);
                List<String> rows = new ArrayList<>();
                int batches = 0;
                try (CloseableBatchIterator it = adapter.execute(ctx)) {
                    while (it.hasNext()) {
                        try (RecordBatch b = it.next()) {
                            batches++;
                            // A run handed on untouched goes on whole, as a selection of its input batch.
                            assertTrue("built batch of at most " + OUT_BATCH + " rows",
                                    b instanceof SelectionVectorBatch || b.rowCount() <= OUT_BATCH);
                            rows.addAll(lines(b));
                        }
                    }
                }
                assertEquals(model, expected(), rows);
                assertTrue(model + ": several output batches", batches > BATCHES);
                assertEquals(model, BATCHES * ROWS_PER_BATCH, adapter.rowsOut());
            });
        }
    }

    @Test
    public void stoppingEarlyReleasesBatchesBeingBuilt() {
        for (String model : List.of("heap", "arrow", "line")) {
            withContext(model, ctx -> {
                // Rewrites every row, so every output batch is built on the pool.
                OldAnalysisAdapter adapter = adapter(() -> new Analysis() {
                    @Override
                    public void process(Row r) {
                        nextProcessor().process(new RowBase(r.chr + "\t" + r.pos + "\tx"));
                    }
                });
                CloseableBatchIterator it = adapter.execute(ctx);
                assertTrue(it.hasNext());
                try (RecordBatch first = it.next()) {
                    assertEquals("chr1\t1\tx", lines(first).get(0));
                }
                // Asking for a second batch starts building ahead of the consumer.
                assertTrue(it.hasNext());
                // More are in hand, built or being built: closing waits for and releases them.
                it.close();
                it.close();
                if (ctx.rowModel() instanceof ArrowRowModel arrow) {
                    assertEquals("every buffer released", 0, arrow.allocatedBytes());
                }
            });
        }
    }

    /** Every batch built, the first handed on and the ones built ahead of the consumer alike, is closed once. */
    @Test
    public void everyBatchBuiltIsClosedWhenStoppingEarly() {
        CountingModel model = new CountingModel();
        ExecutorService exec = Executors.newSingleThreadExecutor();
        try {
            ExecutionContext ctx = context(exec, model);
            OldAnalysisAdapter adapter = adapter(() -> new Analysis() {
                @Override
                public void process(Row r) {
                    nextProcessor().process(new RowBase(r.chr + "\t" + r.pos + "\tx"));
                }
            });
            CloseableBatchIterator it = adapter.execute(ctx);
            assertTrue(it.hasNext());
            it.next().close();
            assertTrue(it.hasNext());
            it.close();
            assertTrue("batches were built ahead of the consumer", model.built.get() > 1);
            assertEquals(model.built.get(), model.closed.get());
        } finally {
            exec.shutdownNow();
        }
    }

    /** The heap model, counting the batches it builds and how many of them are closed. */
    private static final class CountingModel implements RowModel {
        private final RowModel heap = RowModels.defaultModel();
        final AtomicInteger built = new AtomicInteger();
        final AtomicInteger closed = new AtomicInteger();

        @Override
        public String name() {
            return "counting";
        }

        @Override
        public RecordBatch wrap(Schema schema, List<ColumnVector> columns, int rowCount) {
            return heap.wrap(schema, columns, rowCount);
        }

        @Override
        public BatchBuilder newBuilder(Schema schema, int capacity) {
            BatchBuilder b = heap.newBuilder(schema, capacity);
            return new BatchBuilder() {
                public void setString(int col, int row, String value) { b.setString(col, row, value); }
                public void setInt(int col, int row, int value) { b.setInt(col, row, value); }
                public void setLong(int col, int row, long value) { b.setLong(col, row, value); }
                public void setDouble(int col, int row, double value) { b.setDouble(col, row, value); }
                public void setBoolean(int col, int row, boolean value) { b.setBoolean(col, row, value); }
                public void setNull(int col, int row) { b.setNull(col, row); }
                public void setFromText(int col, int row, String text) { b.setFromText(col, row, text); }
                public void setFromText(int col, int row, CharSequence line, int from, int to) {
                    b.setFromText(col, row, line, from, to);
                }
                public void setFromText(int col, int row, byte[] line, int from, int to) {
                    b.setFromText(col, row, line, from, to);
                }
                public void expectLineBytes(long bytes) { b.expectLineBytes(bytes); }
                public boolean appendLine(int row, byte[] src, int from, int[] ends, int endsAt) {
                    return b.appendLine(row, src, from, ends, endsAt);
                }
                public void close() { b.close(); }

                public RecordBatch build(int rowCount) {
                    RecordBatch batch = b.build(rowCount);
                    built.incrementAndGet();
                    return new RecordBatch() {
                        private boolean done;
                        public Schema schema() { return batch.schema(); }
                        public int rowCount() { return batch.rowCount(); }
                        public List<ColumnVector> columns() { return batch.columns(); }
                        public void close() {
                            if (done) return;
                            done = true;
                            closed.incrementAndGet();
                            batch.close();
                        }
                    };
                }
            };
        }
    }

    @Test
    public void aBatchThatFailsToBuildFailsAsItWouldHaveOnTheCallersThread() {
        withContext("heap", ctx -> {
            OldAnalysisAdapter adapter = adapter(() -> new Analysis() {
                @Override
                public void process(Row r) {
                    Row out = new RowBase(r.chr + "\t" + r.pos + "\tx");
                    if (r.pos == 500) {
                        out = new RowBase(r.chr + "\t" + r.pos + "\tx") {
                            @Override
                            public CharSequence getAllCols() {
                                throw new IllegalArgumentException("cannot render row 500");
                            }
                        };
                    }
                    nextProcessor().process(out);
                }
            });
            try (CloseableBatchIterator it = adapter.execute(ctx)) {
                while (it.hasNext()) it.next().close();
                fail("Expected the row that cannot be rendered to fail the query");
            } catch (IllegalArgumentException e) {
                assertEquals("cannot render row 500", e.getMessage());
            }
        });
    }

    private static OldAnalysisAdapter adapter(Supplier<Analysis> analysis) {
        DataSource src = new MemoryDataSource(SCHEMA, input());
        PhysicalPlan scan = new ScanExec(src, List.of(), SCHEMA);
        return new OldAnalysisAdapter(scan, analysis, SCHEMA, OUT_BATCH);
    }

    private interface Body {
        void run(ExecutionContext ctx);
    }

    private static void withContext(String modelName, Body body) {
        ExecutorService exec = Executors.newSingleThreadExecutor();
        RowModel model = RowModels.require(modelName);
        try {
            body.run(context(exec, model));
        } finally {
            model.close();
            exec.shutdownNow();
        }
    }

    private static ExecutionContext context(ExecutorService exec, RowModel model) {
        return new ExecutionContext() {
            public Path projectRoot() { return Paths.get("."); }
            public int parallelism() { return 1; }
            public String queryId() { return "t"; }
            public DataSource open(String p) { return null; }
            public ExecutorService executor() { return exec; }
            public RowModel rowModel() { return model; }
        };
    }

    private static List<String> lines(RecordBatch b) {
        List<String> out = new ArrayList<>();
        for (int r = 0; r < b.rowCount(); r++) {
            StringBuilder sb = new StringBuilder();
            for (int c = 0; c < b.schema().size(); c++) {
                if (c > 0) sb.append('\t');
                if (!b.column(c).isNull(r)) sb.append(b.column(c).getString(r));
            }
            out.add(sb.toString());
        }
        return out;
    }
}
