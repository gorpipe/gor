package org.gorpipe.gornew;

import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.Field;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.sources.MemoryDataSource;
import org.gorpipe.gornew.sources.NorFileDataSource;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

public class NorContextTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void norFileDataSourceForcesNonOrdered() {
        Schema ordered = Schema.ordered(List.of(
                new Field("Chrom", DataType.STRING),
                new Field("Pos", DataType.INT),
                new Field("Val", DataType.STRING)));
        MemoryDataSource mem = new MemoryDataSource(ordered, List.of());
        NorFileDataSource nor = new NorFileDataSource(mem);
        assertFalse(nor.schema().genomicOrdered());
        assertEquals(3, nor.schema().size());
    }

    @Test
    public void norSourcePreservesRows() throws Exception {
        File f = tmp.newFile("test.tsv");
        Files.writeString(f.toPath(), "Name\tScore\nAlice\t10\nBob\t20\n");
        NorFileDataSource nor = new NorFileDataSource(
                new org.gorpipe.gornew.sources.TsvFileDataSource(
                        f.toPath(),
                        new Schema(List.of(
                                new Field("Name", DataType.STRING),
                                new Field("Score", DataType.INT)), false)));
        assertFalse(nor.schema().genomicOrdered());
        List<String> rows = drainSource(nor);
        assertEquals(2, rows.size());
        assertEquals("Alice\t10", rows.get(0));
    }

    @Test
    public void joinOnNorInputThrowsAtPlanTime() {
        Schema norSchema = new Schema(List.of(
                new Field("Chrom", DataType.STRING),
                new Field("Pos", DataType.INT)), false); // genomicOrdered = false
        Schema gorSchema = Schema.ordered(List.of(
                new Field("Chrom", DataType.STRING),
                new Field("Pos", DataType.INT)));
        MemoryDataSource norSrc = new MemoryDataSource(norSchema, List.of());
        MemoryDataSource gorSrc = new MemoryDataSource(gorSchema, List.of());
        org.gorpipe.gornew.logical.Scan norScan =
                new org.gorpipe.gornew.logical.Scan("nor", norSrc);
        org.gorpipe.gornew.logical.Scan gorScan =
                new org.gorpipe.gornew.logical.Scan("gor", gorSrc);
        org.gorpipe.gornew.logical.Join join = new org.gorpipe.gornew.logical.Join(norScan, gorScan);
        try {
            join.schema(); // should throw
            fail("Expected IllegalArgumentException for JOIN on non-ordered input");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("genomically ordered"));
        }
    }

    private static List<String> drainSource(org.gorpipe.gornew.api.DataSource src) {
        List<String> out = new ArrayList<>();
        try (CloseableBatchIterator it = src.partitions().get(0).scan(List.of())) {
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
