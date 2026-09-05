package org.gorpipe.gornew;

import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataSource;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.ExecutionContext;
import org.gorpipe.gornew.api.Field;
import org.gorpipe.gornew.api.IntColumn;
import org.gorpipe.gornew.api.NullBitmap;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.api.StringColumn;
import org.gorpipe.gornew.physical.PhysicalPlan;
import org.gorpipe.gornew.physical.ScanExec;
import org.gorpipe.gornew.physical.SortExec;
import org.gorpipe.gornew.sources.MemoryDataSource;
import org.junit.Test;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Regression tests for SortExec's spill path. Rows were written as tab-joined toString() with no
 * escaping, so a value containing a tab or a newline shifted every following column on read-back
 * and null was indistinguishable from empty. The k-way merge also used a PriorityQueue, which is
 * not stable, so equal keys came out in a different order than the in-memory TimSort path.
 */
public class SortSpillFidelityTest {

    private final ExecutionContext ctx = new ExecutionContext() {
        public Path projectRoot() { return Paths.get("."); }
        public int parallelism() { return 1; }
        public String queryId() { return "sort-spill"; }
        public DataSource open(String path) { return null; }
    };

    private static final Schema SCHEMA = new Schema(List.of(
            new Field("Chrom", DataType.STRING),
            new Field("Pos", DataType.INT),
            new Field("Val", DataType.STRING)), false);

    @Test
    public void spilledStringWithTabKeepsColumnAlignment() {
        String[] chrs = {"chr1", "chr1", "chr1", "chr1"};
        int[] poses = {400, 300, 200, 100};
        String[] vals = {"plain", "has\ttab", "has\nnewline", "has\\backslash"};
        List<List<String>> rows = sortSpilled(chrs, poses, vals, null);

        assertEquals(4, rows.size());
        for (List<String> row : rows) {
            assertEquals("column count shifted: " + row, 3, row.size());
            assertEquals("chr1", row.get(0));
        }
        assertEquals(List.of("chr1", "100", "has\\backslash"), rows.get(0));
        assertEquals(List.of("chr1", "200", "has\nnewline"), rows.get(1));
        assertEquals(List.of("chr1", "300", "has\ttab"), rows.get(2));
        assertEquals(List.of("chr1", "400", "plain"), rows.get(3));
    }

    @Test
    public void spilledNullIsDistinctFromEmptyString() {
        String[] chrs = {"chr1", "chr1", "chr1"};
        int[] poses = {300, 200, 100};
        String[] vals = {"x", "", null};
        NullBitmap valNulls = new NullBitmap(3);
        valNulls.setNull(2); // the Pos=100 row has a null Val, the Pos=200 row an empty one

        List<RecordBatch> batches = sortSpilledBatches(chrs, poses, vals, valNulls);
        List<Boolean> nullFlags = new ArrayList<>();
        List<String> valsOut = new ArrayList<>();
        for (RecordBatch b : batches) {
            for (int r = 0; r < b.rowCount(); r++) {
                nullFlags.add(b.column(2).isNull(r));
                valsOut.add(b.column(2).isNull(r) ? null : b.column(2).getString(r));
            }
        }
        assertEquals(3, nullFlags.size());
        assertTrue("Pos=100 Val was null on the way in", nullFlags.get(0));
        assertFalse("Pos=200 Val was an empty string, not null", nullFlags.get(1));
        assertEquals("", valsOut.get(1));
        assertEquals("x", valsOut.get(2));
    }

    @Test
    public void spilledSortIsStableForEqualKeys() {
        // Six rows all on chr1/100 — their relative order must survive the spill and merge.
        String[] chrs = {"chr1", "chr1", "chr1", "chr1", "chr1", "chr1"};
        int[] poses = {100, 100, 100, 100, 100, 100};
        String[] vals = {"a", "b", "c", "d", "e", "f"};
        List<List<String>> rows = sortSpilled(chrs, poses, vals, null);
        assertEquals(6, rows.size());
        List<String> order = new ArrayList<>();
        for (List<String> row : rows) order.add(row.get(2));
        assertEquals(List.of("a", "b", "c", "d", "e", "f"), order);
    }

    @Test
    public void spilledSortWithNullPosDoesNotThrow() {
        String[] chrs = {"chr1", "chr1", "chr1"};
        int[] poses = {300, 0, 100};
        String[] vals = {"x", "y", "z"};
        NullBitmap posNulls = new NullBitmap(3);
        posNulls.setNull(1); // middle row has no Pos

        RecordBatch b = new RecordBatch(SCHEMA,
                List.of((ColumnVector) new StringColumn(chrs), new IntColumn(poses, posNulls),
                        new StringColumn(vals)),
                3);
        List<List<String>> rows = drain(sortOf(new MemoryDataSource(SCHEMA, List.of(b)), 2));
        assertEquals(3, rows.size());
        // Null sorts first, then 100, then 300.
        assertEquals("", rows.get(0).get(1));
        assertEquals("100", rows.get(1).get(1));
        assertEquals("300", rows.get(2).get(1));
    }

    @Test
    public void inMemorySortIsStableForEqualKeys() {
        String[] chrs = {"chr1", "chr1", "chr1"};
        int[] poses = {100, 100, 100};
        String[] vals = {"a", "b", "c"};
        RecordBatch b = new RecordBatch(SCHEMA,
                List.of((ColumnVector) new StringColumn(chrs), new IntColumn(poses), new StringColumn(vals)),
                3);
        // Threshold above the row count keeps everything in memory.
        List<List<String>> rows = drain(sortOf(new MemoryDataSource(SCHEMA, List.of(b)), 100));
        assertEquals(List.of("a", "b", "c"),
                List.of(rows.get(0).get(2), rows.get(1).get(2), rows.get(2).get(2)));
    }

    // --- helpers ---

    private List<List<String>> sortSpilled(String[] chrs, int[] poses, String[] vals, NullBitmap valNulls) {
        List<List<String>> out = new ArrayList<>();
        for (RecordBatch b : sortSpilledBatches(chrs, poses, vals, valNulls)) {
            for (int r = 0; r < b.rowCount(); r++) {
                List<String> row = new ArrayList<>(b.schema().size());
                for (int c = 0; c < b.schema().size(); c++) {
                    row.add(b.column(c).isNull(r) ? "" : b.column(c).getString(r));
                }
                out.add(row);
            }
        }
        return out;
    }

    private List<RecordBatch> sortSpilledBatches(String[] chrs, int[] poses, String[] vals, NullBitmap valNulls) {
        StringColumn valCol = valNulls == null ? new StringColumn(vals) : new StringColumn(vals, valNulls);
        RecordBatch b = new RecordBatch(SCHEMA,
                List.of((ColumnVector) new StringColumn(chrs), new IntColumn(poses), valCol),
                chrs.length);
        // A threshold of 2 forces several spill files for these inputs.
        SortExec sort = sortOf(new MemoryDataSource(SCHEMA, List.of(b)), 2);
        List<RecordBatch> out = new ArrayList<>();
        try (CloseableBatchIterator it = sort.execute(ctx)) {
            while (it.hasNext()) out.add(it.next());
        }
        return out;
    }

    private SortExec sortOf(MemoryDataSource src, int threshold) {
        PhysicalPlan scan = new ScanExec(src, List.of(), src.schema());
        return new SortExec(scan, src.schema(), threshold);
    }

    private List<List<String>> drain(SortExec sort) {
        List<List<String>> out = new ArrayList<>();
        try (CloseableBatchIterator it = sort.execute(ctx)) {
            while (it.hasNext()) {
                RecordBatch b = it.next();
                for (int r = 0; r < b.rowCount(); r++) {
                    List<String> row = new ArrayList<>(b.schema().size());
                    for (int c = 0; c < b.schema().size(); c++) {
                        row.add(b.column(c).isNull(r) ? "" : b.column(c).getString(r));
                    }
                    out.add(row);
                }
            }
        }
        return out;
    }
}
