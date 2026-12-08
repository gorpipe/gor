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

        RecordBatch b = RecordBatch.of(SCHEMA,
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
        RecordBatch b = RecordBatch.of(SCHEMA,
                List.of((ColumnVector) new StringColumn(chrs), new IntColumn(poses), new StringColumn(vals)),
                3);
        // Threshold above the row count keeps everything in memory.
        List<List<String>> rows = drain(sortOf(new MemoryDataSource(SCHEMA, List.of(b)), 100));
        assertEquals(List.of("a", "b", "c"),
                List.of(rows.get(0).get(2), rows.get(1).get(2), rows.get(2).get(2)));
    }

    /**
     * Rows read from text are spilled as the lines they are and merged back as lines: the result
     * is the in-memory sort's, cell for cell, under both row models — numbers keep their text,
     * empty cells stay null, and text that looks like an escape is taken as written.
     */
    @Test
    public void spilledLinesSortAsTheyDoInMemory() throws Exception {
        Path dir = java.nio.file.Files.createTempDirectory("sort-spill-lines");
        Path file = dir.resolve("in.gor");
        java.nio.file.Files.writeString(file, String.join("\n",
                "##types:S,I,D,S,S",
                "#Chrom\tPos\tVal\tNum\tTxt",
                "chr2\t5\t0.3010\t007\tplain",
                "chr1\t9\t1e-3\tx\ta\\b",
                "chr1\t9\t0.5\t\tc",
                "chr1\t3\t\t12\t\\E",
                "chr10\t1\t2.50\t-0\t\\N",
                "chr1\t9\t0.5\tx\tb",
                "chr1\t9\t0.5\t\tc",
                "chrX\t2\t3\tz\t\\\\t") + "\n");
        try {
            for (String model : List.of("heap", "arrow")) {
                org.gorpipe.gornew.api.RowModel rm = org.gorpipe.gornew.api.RowModels.require(model);
                ExecutionContext withModel = new ExecutionContext() {
                    public Path projectRoot() { return dir; }
                    public int parallelism() { return 1; }
                    public String queryId() { return "sort-spill-lines"; }
                    public DataSource open(String path) { return null; }
                    public org.gorpipe.gornew.api.RowModel rowModel() { return rm; }
                };
                try {
                    List<List<String>> inMemory = drainWithNulls(sortOfFile(file, 100), withModel);
                    List<List<String>> spilled = drainWithNulls(sortOfFile(file, 2), withModel);
                    assertEquals(model, inMemory, spilled);
                    assertEquals(model, 8, spilled.size());
                    assertEquals(model, List.of("chr1", "3", "<null>", "12", "\\E"), spilled.get(0));
                    assertEquals(model, List.of("chr2", "5", "0.3010", "007", "plain"), spilled.get(6));
                } finally {
                    rm.close();
                }
            }
        } finally {
            java.nio.file.Files.deleteIfExists(file);
            java.nio.file.Files.deleteIfExists(dir);
        }
    }

    private static SortExec sortOfFile(Path file, int threshold) {
        DataSource src = new org.gorpipe.gornew.sources.GorFileDataSource(file);
        PhysicalPlan scan = new ScanExec(src, List.of(), src.schema());
        return new SortExec(scan, src.schema(), threshold);
    }

    private static List<List<String>> drainWithNulls(SortExec sort, ExecutionContext ctx) {
        List<List<String>> out = new ArrayList<>();
        try (CloseableBatchIterator it = sort.execute(ctx)) {
            while (it.hasNext()) {
                try (RecordBatch b = it.next()) {
                    for (int r = 0; r < b.rowCount(); r++) {
                        List<String> row = new ArrayList<>(b.schema().size());
                        for (int c = 0; c < b.schema().size(); c++) {
                            row.add(b.column(c).isNull(r) ? "<null>" : b.column(c).getString(r));
                        }
                        out.add(row);
                    }
                }
            }
        }
        return out;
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
        RecordBatch b = RecordBatch.of(SCHEMA,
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
