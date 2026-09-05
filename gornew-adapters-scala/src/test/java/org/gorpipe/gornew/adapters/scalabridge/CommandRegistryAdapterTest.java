package org.gorpipe.gornew.adapters.scalabridge;

import gorsat.Commands.Analysis;
import org.gorpipe.gor.session.GorContext;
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
import org.junit.BeforeClass;
import org.junit.Test;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.Assert.assertEquals;

public class CommandRegistryAdapterTest {

    @BeforeClass
    public static void setupOldEngine() {
        OldEngineTestSupport.ensureOldEngineReady();
    }

    @Test
    public void wrapsOldTopCommand() {
        Schema schema = Schema.ordered(List.of(
                new Field("Chrom", DataType.STRING),
                new Field("Pos", DataType.INT),
                new Field("Val", DataType.STRING)));
        String[] chr = {"chr1", "chr1", "chr2", "chr2"};
        int[] pos = {100, 200, 50, 300};
        String[] val = {"a", "b", "c", "d"};
        RecordBatch batch = new RecordBatch(schema,
                List.of((ColumnVector) new StringColumn(chr), new IntColumn(pos), new StringColumn(val)),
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
            GorContext gc = CommandRegistryAdapter.defaultContext("", "/tmp/gornew-cache-" + System.nanoTime());

            // Build the old TOP command and wrap it.
            OldAnalysisAdapter top = new OldAnalysisAdapter(
                    scan,
                    CommandRegistryAdapter.factory("TOP", new String[]{"2"}, "Chrom\tPos\tVal", gc),
                    schema,
                    1024);

            List<String> rows = drain(top, ctx);
            assertEquals(2, rows.size());
            assertEquals("chr1\t100\ta", rows.get(0));
            assertEquals("chr1\t200\tb", rows.get(1));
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
