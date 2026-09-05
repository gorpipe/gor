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
import org.gorpipe.gornew.physical.ScanExec;
import org.junit.After;
import org.junit.Test;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.Assert.assertEquals;

public class ParallelScanTest {

    private final ExecutorService exec = Executors.newFixedThreadPool(4);

    @After
    public void tearDown() {
        exec.shutdownNow();
    }

    @Test
    public void drainsMultiplePartitionsInOrder() {
        Schema schema = Schema.ordered(List.of(
                new Field("Chrom", DataType.STRING),
                new Field("Pos", DataType.INT)));
        DataSource src = new DataSource() {
            @Override public Schema schema() { return schema; }
            @Override public List<Partition> partitions() {
                return List.of(partition(schema, "p1", 100), partition(schema, "p2", 200), partition(schema, "p3", 300));
            }
        };
        ExecutionContext ctx = new ExecutionContext() {
            public Path projectRoot() { return Paths.get("."); }
            public int parallelism() { return 4; }
            public String queryId() { return "t"; }
            public DataSource open(String p) { return null; }
            public ExecutorService executor() { return exec; }
        };
        ScanExec scan = new ScanExec(src, List.of(), schema);
        List<String> rows = new ArrayList<>();
        try (CloseableBatchIterator it = scan.execute(ctx)) {
            while (it.hasNext()) {
                RecordBatch b = it.next();
                for (int r = 0; r < b.rowCount(); r++) {
                    rows.add(b.column(0).getString(r) + "\t" + b.column(1).getInt(r));
                }
            }
        }
        assertEquals(3, rows.size());
        assertEquals("p1\t100", rows.get(0));
        assertEquals("p2\t200", rows.get(1));
        assertEquals("p3\t300", rows.get(2));
    }

    private static Partition partition(Schema schema, String chr, int pos) {
        return new Partition() {
            public Schema schema() { return schema; }
            public CloseableBatchIterator scan(List<String> projection) {
                return new CloseableBatchIterator() {
                    boolean yielded = false;
                    public boolean hasNext() { return !yielded; }
                    public RecordBatch next() {
                        yielded = true;
                        return new RecordBatch(schema,
                                List.of((ColumnVector) new StringColumn(new String[]{chr}),
                                        new IntColumn(new int[]{pos})),
                                1);
                    }
                    public void close() {}
                };
            }
        };
    }
}
