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
import org.gorpipe.gornew.physical.SortExec;
import org.gorpipe.gornew.physical.PhysicalPlan;
import org.gorpipe.gornew.physical.ScanExec;
import org.gorpipe.gornew.sources.MemoryDataSource;
import org.junit.Test;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;

public class SortTest {

    private ExecutionContext ctx = new ExecutionContext() {
        public Path projectRoot() { return Paths.get("."); }
        public int parallelism() { return 1; }
        public String queryId() { return "sort"; }
        public DataSource open(String path) { return null; }
    };

    private MemoryDataSource unorderedSource() {
        Schema schema = new Schema(List.of(
                new Field("Chrom", DataType.STRING),
                new Field("Pos", DataType.INT),
                new Field("Val", DataType.STRING)), false);
        String[] chrs = {"chr2", "chr1", "chr2", "chr1", "chr1"};
        int[] poses = {50, 300, 100, 100, 200};
        String[] vals = {"a", "b", "c", "d", "e"};
        RecordBatch b = new RecordBatch(schema,
                List.of((ColumnVector) new StringColumn(chrs), new IntColumn(poses), new StringColumn(vals)),
                5);
        return new MemoryDataSource(schema, List.of(b));
    }

    @Test
    public void sortInMemory() {
        MemoryDataSource src = unorderedSource();
        PhysicalPlan scan = new ScanExec(src, List.of(), src.schema());
        SortExec sort = new SortExec(scan, src.schema());

        List<String> rows = drain(sort);
        assertEquals(5, rows.size());
        assertEquals("chr1\t100\td", rows.get(0));
        assertEquals("chr1\t200\te", rows.get(1));
        assertEquals("chr1\t300\tb", rows.get(2));
        assertEquals("chr2\t50\ta", rows.get(3));
        assertEquals("chr2\t100\tc", rows.get(4));
    }

    @Test
    public void sortWithSpill() {
        MemoryDataSource src = unorderedSource();
        PhysicalPlan scan = new ScanExec(src, List.of(), src.schema());
        // Threshold 2: force multiple spill files.
        SortExec sort = new SortExec(scan, src.schema(), 2);

        List<String> rows = drain(sort);
        assertEquals(5, rows.size());
        assertEquals("chr1\t100\td", rows.get(0));
        assertEquals("chr1\t200\te", rows.get(1));
        assertEquals("chr1\t300\tb", rows.get(2));
        assertEquals("chr2\t50\ta", rows.get(3));
        assertEquals("chr2\t100\tc", rows.get(4));
    }

    private List<String> drain(PhysicalPlan plan) {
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
