package org.gorpipe.gornew;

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
import org.gorpipe.gornew.optimizer.Optimizer;
import org.gorpipe.gornew.parser.QueryParser;
import org.gorpipe.gornew.physical.PhysicalPlan;
import org.gorpipe.gornew.planner.QueryPlanner;
import org.gorpipe.gornew.sources.MemoryDataSource;
import org.junit.Test;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;

public class MergeTest {

    private static MemoryDataSource rows(String name, String[] chrs, int[] poses) {
        Schema schema = Schema.ordered(List.of(
                new Field("Chrom", DataType.STRING),
                new Field("Pos", DataType.INT),
                new Field("Src", DataType.STRING)));
        String[] srcs = new String[chrs.length];
        java.util.Arrays.fill(srcs, name);
        RecordBatch b = new RecordBatch(schema,
                List.of((ColumnVector) new StringColumn(chrs), new IntColumn(poses), new StringColumn(srcs)),
                chrs.length);
        return new MemoryDataSource(schema, List.of(b));
    }

    @Test
    public void mergeTwoOrderedSources() {
        MemoryDataSource a = rows("A", new String[]{"chr1", "chr1", "chr2"}, new int[]{100, 300, 100});
        MemoryDataSource b = rows("B", new String[]{"chr1", "chr2", "chr2"}, new int[]{200, 50, 150});

        ExecutionContext ctx = new ExecutionContext() {
            public Path projectRoot() { return Paths.get("."); }
            public int parallelism() { return 1; }
            public String queryId() { return "t"; }
            public DataSource open(String path) { return path.equals("a") ? a : b; }
        };

        List<String> rows = run(ctx, "gor a | merge b");
        assertEquals(6, rows.size());
        assertEquals("chr1\t100\tA", rows.get(0));
        assertEquals("chr1\t200\tB", rows.get(1));
        assertEquals("chr1\t300\tA", rows.get(2));
        assertEquals("chr2\t50\tB", rows.get(3));
        assertEquals("chr2\t100\tA", rows.get(4));
        assertEquals("chr2\t150\tB", rows.get(5));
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
