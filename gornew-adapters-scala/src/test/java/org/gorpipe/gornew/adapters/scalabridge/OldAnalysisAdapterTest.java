package org.gorpipe.gornew.adapters.scalabridge;

import gorsat.Commands.Analysis;
import org.gorpipe.gor.model.Row;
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
import org.gorpipe.gornew.physical.ScanExec;
import org.gorpipe.gornew.sources.MemoryDataSource;
import org.junit.Test;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.Assert.assertEquals;

public class OldAnalysisAdapterTest {

    @Test
    public void passesRowsThroughDefaultAnalysis() {
        Schema schema = Schema.ordered(List.of(
                new Field("Chrom", DataType.STRING),
                new Field("Pos", DataType.INT),
                new Field("Val", DataType.STRING)));
        String[] chr = {"chr1", "chr1", "chr2"};
        int[] pos = {100, 200, 50};
        String[] val = {"a", "b", "c"};
        RecordBatch batch = RecordBatch.of(schema,
                List.of((ColumnVector) new StringColumn(chr), new IntColumn(pos), new StringColumn(val)),
                3);
        DataSource src = new MemoryDataSource(schema, List.of(batch));

        ExecutorService exec = Executors.newSingleThreadExecutor();
        try {
            ExecutionContext ctx = new ExecutionContext() {
                public Path projectRoot() { return Paths.get("."); }
                public int parallelism() { return 1; }
                public String queryId() { return "t"; }
                public DataSource open(String p) { return null; }
                public ExecutorService executor() { return exec; }
            };

            PhysicalPlan scan = new ScanExec(src, List.of(), schema);
            // The default Analysis is a pure pass-through (its `process` forwards to nextProcessor).
            OldAnalysisAdapter adapter = new OldAnalysisAdapter(scan, () -> new Analysis() {}, schema, 1024);

            List<String> rows = drain(adapter, ctx);
            assertEquals(3, rows.size());
            assertEquals("chr1\t100\ta", rows.get(0));
            assertEquals("chr1\t200\tb", rows.get(1));
            assertEquals("chr2\t50\tc", rows.get(2));
        } finally {
            exec.shutdownNow();
        }
    }

    @Test
    public void filtersRowsViaCustomAnalysis() {
        Schema schema = Schema.ordered(List.of(
                new Field("Chrom", DataType.STRING),
                new Field("Pos", DataType.INT)));
        String[] chr = {"chr1", "chr1", "chr2", "chr2"};
        int[] pos = {100, 200, 50, 300};
        RecordBatch batch = RecordBatch.of(schema,
                List.of((ColumnVector) new StringColumn(chr), new IntColumn(pos)),
                4);
        DataSource src = new MemoryDataSource(schema, List.of(batch));

        ExecutorService exec = Executors.newSingleThreadExecutor();
        try {
            ExecutionContext ctx = new ExecutionContext() {
                public Path projectRoot() { return Paths.get("."); }
                public int parallelism() { return 1; }
                public String queryId() { return "t"; }
                public DataSource open(String p) { return null; }
                public ExecutorService executor() { return exec; }
            };

            PhysicalPlan scan = new ScanExec(src, List.of(), schema);
            // A custom Analysis that drops rows on chr2.
            OldAnalysisAdapter adapter = new OldAnalysisAdapter(scan, () -> new Analysis() {
                @Override
                public void process(Row r) {
                    if (!"chr2".equals(r.chr) && nextProcessor() != null) nextProcessor().process(r);
                }
            }, schema, 1024);

            List<String> rows = drain(adapter, ctx);
            assertEquals(2, rows.size());
            assertEquals("chr1\t100", rows.get(0));
            assertEquals("chr1\t200", rows.get(1));
        } finally {
            exec.shutdownNow();
        }
    }

    /** A command may move a row without rewriting its text, as PILEUP does; the move counts. */
    @Test
    public void aRowMovedByTheCommandKeepsItsNewPosition() {
        Schema schema = Schema.ordered(List.of(
                new Field("Chrom", DataType.STRING),
                new Field("Pos", DataType.INT),
                new Field("Val", DataType.STRING)));
        RecordBatch batch = RecordBatch.of(schema,
                List.of((ColumnVector) new StringColumn(new String[]{"chr1", "chr1"}),
                        new IntColumn(new int[]{100, 200}), new StringColumn(new String[]{"a", "b"})),
                2);
        DataSource src = new MemoryDataSource(schema, List.of(batch));
        ExecutorService exec = Executors.newSingleThreadExecutor();
        try {
            ExecutionContext ctx = new ExecutionContext() {
                public Path projectRoot() { return Paths.get("."); }
                public int parallelism() { return 1; }
                public String queryId() { return "t"; }
                public DataSource open(String p) { return null; }
                public ExecutorService executor() { return exec; }
            };
            PhysicalPlan scan = new ScanExec(src, List.of(), schema);
            OldAnalysisAdapter adapter = new OldAnalysisAdapter(scan, () -> new Analysis() {
                @Override
                public void process(Row r) {
                    r.pos = r.pos + 5;
                    nextProcessor().process(r);
                }
            }, schema, 1024);
            assertEquals(List.of("chr1\t105\ta", "chr1\t205\tb"), drain(adapter, ctx));
        } finally {
            exec.shutdownNow();
        }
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
}
