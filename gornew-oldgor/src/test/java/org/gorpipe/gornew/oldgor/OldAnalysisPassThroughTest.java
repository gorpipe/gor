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
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.api.StringColumn;
import org.gorpipe.gornew.physical.PhysicalPlan;
import org.gorpipe.gornew.physical.SelectionVectorBatch;
import org.junit.Test;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.function.Supplier;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * Rows an old command hands on untouched go out as the input's own rows rather than being written
 * into a new batch; anything else it emits is written out as before, in the order it came.
 */
public class OldAnalysisPassThroughTest {

    private static final Schema SCHEMA = Schema.ordered(List.of(
            new Field("Chrom", DataType.STRING),
            new Field("Pos", DataType.INT),
            new Field("Val", DataType.STRING)));

    private static final ExecutionContext CTX = new ExecutionContext() {
        public Path projectRoot() { return Paths.get("."); }
        public int parallelism() { return 1; }
        public String queryId() { return "t"; }
        public DataSource open(String p) { return null; }
        public ExecutorService executor() { return null; }
    };

    @Test
    public void aCommandPassingEveryRowHandsOnTheInputBatchItself() {
        Input in = new Input(batch("chr1", 1, "a", "chr1", 2, "b"), batch("chr2", 3, "c"));
        Run run = run(in, () -> new Analysis() {}, SCHEMA);
        assertEquals(List.of("chr1\t1\ta", "chr1\t2\tb", "chr2\t3\tc"), run.rows);
        assertSame(in.batches.get(0), run.batches.get(0));
        assertSame(in.batches.get(1), run.batches.get(1));
        in.assertEachClosedOnce();
    }

    @Test
    public void rowsLeftOutMakeASelectionOfTheInputBatch() {
        Input in = new Input(batch("chr1", 1, "a", "chr2", 2, "b", "chr1", 3, "c"));
        Run run = run(in, () -> new Analysis() {
            @Override
            public void process(Row r) {
                if (!"chr2".equals(r.chr)) super.process(r);
            }
        }, SCHEMA);
        assertEquals(List.of("chr1\t1\ta", "chr1\t3\tc"), run.rows);
        assertTrue(run.batches.get(0) instanceof SelectionVectorBatch);
        in.assertEachClosedOnce();
    }

    @Test
    public void aRowChangedInPlaceIsWrittenAsChanged() {
        Input in = new Input(batch("chr1", 1, "a", "chr1", 2, "b"));
        Run run = run(in, () -> new Analysis() {
            @Override
            public void process(Row r) {
                if (r.pos == 2) r.setColumn(0, "x");
                super.process(r);
            }
        }, SCHEMA);
        assertEquals(List.of("chr1\t1\ta", "chr1\t2\tx"), run.rows);
        in.assertEachClosedOnce();
    }

    @Test
    public void rowsHeldBackGoOutInTheOrderTheyCame() {
        Input in = new Input(batch("chr1", 1, "a", "chr1", 2, "b"), batch("chr1", 3, "c", "chr1", 4, "d"));
        Run run = run(in, () -> new Analysis() {
            Row held;

            @Override
            public void process(Row r) {
                if (held != null) super.process(held);
                held = r;
            }

            @Override
            public void finish() {
                if (held != null) super.process(held);
            }
        }, SCHEMA);
        assertEquals(List.of("chr1\t1\ta", "chr1\t2\tb", "chr1\t3\tc", "chr1\t4\td"), run.rows);
        in.assertEachClosedOnce();
    }

    @Test
    public void rowsInterleavedWithRowsTheCommandMakesKeepTheirOrder() {
        Input in = new Input(batch("chr1", 1, "a", "chr1", 2, "b", "chr1", 3, "c"));
        Run run = run(in, () -> new Analysis() {
            @Override
            public void process(Row r) {
                super.process(r);
                super.process(new RowBase(r.chr + "\t" + r.pos + "\tmade"));
                super.process(r);
            }
        }, SCHEMA);
        assertEquals(List.of(
                "chr1\t1\ta", "chr1\t1\tmade", "chr1\t1\ta",
                "chr1\t2\tb", "chr1\t2\tmade", "chr1\t2\tb",
                "chr1\t3\tc", "chr1\t3\tmade", "chr1\t3\tc"), run.rows);
        in.assertEachClosedOnce();
    }

    /**
     * A command that puts a row of its own after every input row, as MERGE of a file with itself
     * does, leaves runs of one untouched row: they are written into full batches with the rows
     * around them, not handed on a batch of one row each.
     */
    @Test
    public void shortRunsBetweenMadeRowsAreWrittenIntoFullBatches() {
        int n = 3 * OldAnalysisAdapter.MIN_PASSED_RUN;
        Input in = new Input(sequence(1, n));
        Run run = run(in, () -> new Analysis() {
            @Override
            public void process(Row r) {
                super.process(r);
                super.process(new RowBase(r.chr + "\t" + r.pos + "\tmade"));
            }
        }, SCHEMA);
        List<String> expected = new ArrayList<>();
        for (int pos = 1; pos <= n; pos++) {
            expected.add("chr1\t" + pos + "\tv" + pos);
            expected.add("chr1\t" + pos + "\tmade");
        }
        assertEquals(expected, run.rows);
        assertEquals(1, run.batches.size());
        in.assertEachClosedOnce();
    }

    /** A run of untouched rows as long as {@code MIN_PASSED_RUN} still goes on as a selection. */
    @Test
    public void longRunsBetweenMadeRowsGoOnAsSelections() {
        int run = OldAnalysisAdapter.MIN_PASSED_RUN;
        Input in = new Input(sequence(1, 2 * run));
        Run out = run(in, () -> new Analysis() {
            @Override
            public void process(Row r) {
                super.process(r);
                if (r.pos == run) super.process(new RowBase(r.chr + "\t" + r.pos + "\tmade"));
            }
        }, SCHEMA);
        assertEquals(2 * run + 1, out.rows.size());
        assertEquals("chr1\t" + run + "\tmade", out.rows.get(run));
        assertEquals(3, out.batches.size());
        assertTrue(out.batches.get(0) instanceof SelectionVectorBatch);
        assertEquals(1, out.batches.get(1).rowCount());
        assertTrue(out.batches.get(2) instanceof SelectionVectorBatch);
        in.assertEachClosedOnce();
    }

    @Test
    public void renamedColumnsGoOutUnderTheirNewNames() {
        Schema renamed = Schema.ordered(List.of(
                new Field("Chrom", DataType.STRING),
                new Field("Pos", DataType.INT),
                new Field("Other", DataType.STRING)));
        Input in = new Input(batch("chr1", 1, "a"));
        Run run = run(in, () -> new Analysis() {}, renamed);
        assertEquals(List.of("chr1\t1\ta"), run.rows);
        assertEquals(renamed.fields(), run.batches.get(0).schema().fields());
        in.assertEachClosedOnce();
    }

    @Test
    public void closingEarlyClosesWhatWasNotHandedOn() {
        Input in = new Input(batch("chr1", 1, "a"), batch("chr1", 2, "b"));
        OldAnalysisAdapter adapter = new OldAnalysisAdapter(in, () -> new Analysis() {}, SCHEMA, 1);
        try (CloseableBatchIterator it = adapter.execute(CTX)) {
            assertTrue(it.hasNext());
        }
        // The first batch was read and is waiting to be handed on; the second was never read.
        assertEquals(1, in.batches.get(0).closes);
        assertEquals(0, in.batches.get(1).closes);
    }

    /** Batches of rows the command makes are built ahead only once a second batch is asked for. */
    @Test
    public void theFirstBatchOfMadeRowsIsServedWithoutReadingAhead() {
        Input in = new Input(batch("chr1", 1, "a"), batch("chr1", 2, "b"));
        OldAnalysisAdapter adapter = new OldAnalysisAdapter(in, () -> new Analysis() {
            @Override
            public void process(Row r) {
                super.process(new RowBase(r.chr + "\t" + r.pos + "\tmade"));
            }
        }, SCHEMA, 1);
        try (CloseableBatchIterator it = adapter.execute(CTX)) {
            assertTrue(it.hasNext());
            // The first batch was fed and its rows copied out, so it is closed; the second was
            // never read.
            assertEquals(1, in.batches.get(0).closes);
            assertEquals(0, in.batches.get(1).closes);
            try (RecordBatch first = it.next()) {
                assertEquals(1, first.rowCount());
            }
        }
        assertEquals(0, in.batches.get(1).closes);
    }

    // --- helpers ---

    private record Run(List<String> rows, List<RecordBatch> batches) {}

    private static Run run(PhysicalPlan in, Supplier<Analysis> analysis, Schema out) {
        OldAnalysisAdapter adapter = new OldAnalysisAdapter(in, analysis, out, 1024);
        List<String> rows = new ArrayList<>();
        List<RecordBatch> batches = new ArrayList<>();
        try (CloseableBatchIterator it = adapter.execute(CTX)) {
            while (it.hasNext()) {
                RecordBatch b = it.next();
                batches.add(b);
                for (int r = 0; r < b.rowCount(); r++) {
                    StringBuilder sb = new StringBuilder();
                    for (int c = 0; c < b.schema().size(); c++) {
                        if (c > 0) sb.append('\t');
                        if (!b.column(c).isNull(r)) sb.append(b.column(c).getString(r));
                    }
                    rows.add(sb.toString());
                }
                b.close();
            }
        }
        return new Run(rows, batches);
    }

    /** Rows of (chr, pos, val) triples. */
    private static Counted batch(Object... cells) {
        int n = cells.length / 3;
        String[] chr = new String[n];
        int[] pos = new int[n];
        String[] val = new String[n];
        for (int i = 0; i < n; i++) {
            chr[i] = (String) cells[3 * i];
            pos[i] = (Integer) cells[3 * i + 1];
            val[i] = (String) cells[3 * i + 2];
        }
        return new Counted(RecordBatch.of(SCHEMA,
                List.of((ColumnVector) new StringColumn(chr), new IntColumn(pos), new StringColumn(val)), n));
    }

    /** Rows chr1, pos, "v" + pos for pos from {@code from} to {@code to}. */
    private static Counted sequence(int from, int to) {
        List<Object> cells = new ArrayList<>();
        for (int pos = from; pos <= to; pos++) {
            cells.add("chr1");
            cells.add(pos);
            cells.add("v" + pos);
        }
        return batch(cells.toArray());
    }

    /** A batch that counts how often it is closed. */
    private static final class Counted implements RecordBatch {
        final RecordBatch batch;
        int closes;

        Counted(RecordBatch batch) {
            this.batch = batch;
        }

        public Schema schema() { return batch.schema(); }
        public int rowCount() { return batch.rowCount(); }
        public List<ColumnVector> columns() { return batch.columns(); }
        public void close() { closes++; }
    }

    private static final class Input implements PhysicalPlan {
        final List<Counted> batches;

        Input(Counted... batches) {
            this.batches = List.of(batches);
        }

        void assertEachClosedOnce() {
            for (Counted b : batches) assertEquals(1, b.closes);
        }

        public Schema schema() { return SCHEMA; }
        public List<PhysicalPlan> children() { return List.of(); }
        public long rowsOut() { return 0; }

        public CloseableBatchIterator execute(ExecutionContext ctx) {
            Iterator<Counted> it = batches.iterator();
            return new CloseableBatchIterator() {
                public boolean hasNext() { return it.hasNext(); }
                public RecordBatch next() { return it.next(); }
                public void close() {}
            };
        }
    }
}
