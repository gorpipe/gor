package org.gorpipe.gornew;

import org.gorpipe.gornew.adapters.RangeBoundedDataSource;
import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataSource;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.Field;
import org.gorpipe.gornew.api.IntColumn;
import org.gorpipe.gornew.api.Partition;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.api.StringColumn;
import org.gorpipe.gornew.sources.MemoryDataSource;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;

/**
 * Regression tests for RangeBoundedDataSource under column projection. The range filter reads
 * Chrom and Pos, but the projection pushed into the partition may legitimately exclude them —
 * the filter used to fall back to pos = 0 in that case and drop every row.
 */
public class RangeBoundedProjectionTest {

    private static final Schema SCHEMA = Schema.ordered(List.of(
            new Field("Chrom", DataType.STRING),
            new Field("Pos", DataType.INT),
            new Field("Alt", DataType.STRING)));

    private static DataSource source() {
        String[] chrom = {"chr1", "chr1", "chr1", "chr1", "chr2"};
        int[] pos = {50, 100, 150, 250, 100};
        String[] alt = {"A", "C", "G", "T", "A"};
        RecordBatch batch = new RecordBatch(SCHEMA,
                List.of((ColumnVector) new StringColumn(chrom), new IntColumn(pos), new StringColumn(alt)),
                chrom.length);
        return new MemoryDataSource(SCHEMA, List.of(batch));
    }

    @Test
    public void rangeAppliesWhenProjectionExcludesChromAndPos() {
        DataSource ranged = new RangeBoundedDataSource(source(), "chr1", 100, 200);
        List<List<String>> rows = drain(ranged.partitions().get(0), List.of("Alt"));
        assertEquals(2, rows.size());
        // Only the requested column comes back.
        assertEquals(1, rows.get(0).size());
        assertEquals("C", rows.get(0).get(0));
        assertEquals("G", rows.get(1).get(0));
    }

    @Test
    public void rangeAppliesWhenProjectionExcludesPosOnly() {
        DataSource ranged = new RangeBoundedDataSource(source(), "chr1", 100, 200);
        List<List<String>> rows = drain(ranged.partitions().get(0), List.of("Chrom", "Alt"));
        assertEquals(2, rows.size());
        assertEquals(List.of("chr1", "C"), rows.get(0));
        assertEquals(List.of("chr1", "G"), rows.get(1));
    }

    @Test
    public void rangeWithStartZeroStillFiltersByChromosome() {
        DataSource ranged = new RangeBoundedDataSource(source(), "chr2", 0, 1000);
        List<List<String>> rows = drain(ranged.partitions().get(0), List.of("Alt"));
        assertEquals(1, rows.size());
        assertEquals("A", rows.get(0).get(0));
    }

    @Test
    public void rangeStillWorksWithoutProjection() {
        DataSource ranged = new RangeBoundedDataSource(source(), "chr1", 100, 200);
        List<List<String>> rows = drain(ranged.partitions().get(0), List.of());
        assertEquals(2, rows.size());
        assertEquals(List.of("chr1", "100", "C"), rows.get(0));
        assertEquals(List.of("chr1", "150", "G"), rows.get(1));
    }

    @Test
    public void projectionOrderIsPreserved() {
        DataSource ranged = new RangeBoundedDataSource(source(), "chr1", 100, 200);
        List<List<String>> rows = drain(ranged.partitions().get(0), List.of("Alt", "Chrom"));
        assertEquals(2, rows.size());
        assertEquals(List.of("C", "chr1"), rows.get(0));
        assertEquals(List.of("G", "chr1"), rows.get(1));
    }

    private static List<List<String>> drain(Partition p, List<String> projection) {
        List<List<String>> out = new ArrayList<>();
        try (CloseableBatchIterator it = p.scan(projection)) {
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
