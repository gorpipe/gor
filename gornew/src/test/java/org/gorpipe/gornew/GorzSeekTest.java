package org.gorpipe.gornew;

import htsjdk.samtools.util.BlockCompressedOutputStream;
import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.Partition;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.sources.GorzFileDataSource;
import org.junit.Test;

import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

public class GorzSeekTest {

    @Test
    public void noGoriFileGivesSinglePartition() throws Exception {
        Path gorz = Files.createTempFile("seek-", ".gorz");
        try {
            writeBgzf(gorz, List.of(
                    "#Chrom\tPos\tRef",
                    "chr1\t100\tA",
                    "chr2\t50\tT"));
            GorzFileDataSource src = new GorzFileDataSource(gorz);
            assertEquals(1, src.partitions().size());
        } finally {
            Files.deleteIfExists(gorz);
        }
    }

    @Test
    public void withGoriFileGivesOnePartitionPerChromosome() throws Exception {
        Path gorz = Files.createTempFile("seek-", ".gorz");
        Path gori = gorz.resolveSibling(gorz.getFileName() + ".gori");
        try {
            long[] vfps = writeGorzAndReturnVfps(gorz);
            writeGori(gori, vfps[0], vfps[1]);

            GorzFileDataSource src = new GorzFileDataSource(gorz);
            List<Partition> parts = src.partitions();
            assertEquals(2, parts.size());
        } finally {
            Files.deleteIfExists(gorz);
            Files.deleteIfExists(gori);
        }
    }

    @Test
    public void seekPartitionReadsOnlyTargetChromosome() throws Exception {
        Path gorz = Files.createTempFile("seek-", ".gorz");
        Path gori = gorz.resolveSibling(gorz.getFileName() + ".gori");
        try {
            long[] vfps = writeGorzAndReturnVfps(gorz);
            writeGori(gori, vfps[0], vfps[1]);

            GorzFileDataSource src = new GorzFileDataSource(gorz);
            List<Partition> parts = src.partitions();
            // second partition should only yield chr2 rows
            List<String> rows = drainPartition(parts.get(1));
            assertEquals(2, rows.size());
            assertTrue(rows.get(0).startsWith("chr2\t"));
            assertTrue(rows.get(1).startsWith("chr2\t"));
        } finally {
            Files.deleteIfExists(gorz);
            Files.deleteIfExists(gori);
        }
    }

    /** Regression test for C1: when chr1 VFP == 0, the header must be skipped. */
    @Test
    public void seekPartitionWithVfpZeroSkipsHeader() throws Exception {
        Path gorz = Files.createTempFile("seek-vfp0-", ".gorz");
        Path gori = gorz.resolveSibling(gorz.getFileName() + ".gori");
        try {
            long[] vfps = writeGorzAndReturnVfps(gorz);
            // Force chr1 VFP to 0 to reproduce the header-skip bug.
            writeGori(gori, 0L, vfps[1]);

            GorzFileDataSource src = new GorzFileDataSource(gorz);
            List<Partition> parts = src.partitions();
            assertEquals(2, parts.size());

            // chr1 partition must yield exactly 2 data rows, not 0.
            List<String> chr1Rows = drainPartition(parts.get(0));
            assertEquals(2, chr1Rows.size());
            assertTrue(chr1Rows.get(0).startsWith("chr1\t"));
            assertTrue(chr1Rows.get(1).startsWith("chr1\t"));
        } finally {
            Files.deleteIfExists(gorz);
            Files.deleteIfExists(gori);
        }
    }

    /**
     * A .gorz written by WriteExec carries a "##types:" pragma under the column header, so the
     * first partition has two header lines to skip, not one. Skipping only one made the pragma
     * line parse as a data row whose chromosome did not match, dropping the whole chromosome.
     */
    @Test
    public void seekPartitionWithTypesPragmaSkipsBothHeaderLines() throws Exception {
        Path gorz = Files.createTempFile("seek-types-", ".gorz");
        Path gori = gorz.resolveSibling(gorz.getFileName() + ".gori");
        try {
            long chr1Vfp;
            long chr2Vfp;
            try (BlockCompressedOutputStream out = new BlockCompressedOutputStream(gorz.toFile())) {
                Writer w = new OutputStreamWriter(out, StandardCharsets.UTF_8);
                w.write("#Chrom\tPos\tRef\n");
                w.write("##types:S,I,S\n");
                w.flush();
                out.flush();
                chr1Vfp = out.getFilePointer();
                w.write("chr1\t100\tA\n");
                w.write("chr1\t200\tC\n");
                w.flush();
                out.flush();
                chr2Vfp = out.getFilePointer();
                w.write("chr2\t50\tT\n");
                w.flush();
            }
            // chr1 starts at offset 0 so the partition must skip both header lines.
            writeGori(gori, 0L, chr2Vfp);
            assertTrue(chr1Vfp > 0);

            List<Partition> parts = new GorzFileDataSource(gorz).partitions();
            assertEquals(2, parts.size());

            List<String> chr1Rows = drainPartition(parts.get(0));
            assertEquals(2, chr1Rows.size());
            assertEquals("chr1\t100\tA", chr1Rows.get(0));
            assertEquals("chr1\t200\tC", chr1Rows.get(1));

            assertEquals(1, drainPartition(parts.get(1)).size());
        } finally {
            Files.deleteIfExists(gorz);
            Files.deleteIfExists(gori);
        }
    }


    /** The seek path builds through the query's row model and must release what it hands out. */
    @Test
    public void seekPartitionsReleaseEveryBatch() throws Exception {
        Path gorz = Files.createTempFile("seek-own-", ".gorz");
        Path gori = gorz.resolveSibling(gorz.getFileName() + ".gori");
        try {
            long[] vfps = writeGorzAndReturnVfps(gorz);
            writeGori(gori, vfps[0], vfps[1]);

            org.gorpipe.gornew.support.TrackingRowModel model =
                    new org.gorpipe.gornew.support.TrackingRowModel();
            for (Partition p : new GorzFileDataSource(gorz).partitions()) {
                try (CloseableBatchIterator it = p.scan(List.of(), model)) {
                    while (it.hasNext()) {
                        try (RecordBatch b = it.next()) {
                            assertTrue(b.rowCount() >= 0);
                        }
                    }
                }
            }
            assertEquals("batches left unreleased at " + model.openSites(), 0, model.openSites().size());
            assertTrue("expected the seek path to build through the model", model.openedTotal() > 0);
        } finally {
            Files.deleteIfExists(gorz);
            Files.deleteIfExists(gori);
        }
    }

    // --- helpers ---

    /**
     * Writes a two-chromosome .gorz file and returns {@code [chr1Vfp, chr2Vfp]}.
     * chr1Vfp is the VFP immediately after the header line; chr2Vfp is the VFP
     * immediately after the last chr1 row.
     */
    private static long[] writeGorzAndReturnVfps(Path path) throws Exception {
        long chr1Vfp;
        long chr2Vfp;
        try (BlockCompressedOutputStream out = new BlockCompressedOutputStream(path.toFile())) {
            Writer w = new OutputStreamWriter(out, StandardCharsets.UTF_8);
            w.write("#Chrom\tPos\tRef\n");
            w.flush();
            out.flush();
            chr1Vfp = out.getFilePointer();
            w.write("chr1\t100\tA\n");
            w.write("chr1\t200\tC\n");
            w.flush();
            out.flush();
            chr2Vfp = out.getFilePointer();
            w.write("chr2\t50\tT\n");
            w.write("chr2\t150\tG\n");
            w.flush();
        }
        return new long[]{chr1Vfp, chr2Vfp};
    }

    private static void writeBgzf(Path path, List<String> lines) throws Exception {
        try (BlockCompressedOutputStream out = new BlockCompressedOutputStream(path.toFile())) {
            Writer w = new OutputStreamWriter(out, StandardCharsets.UTF_8);
            for (String l : lines) { w.write(l); w.write('\n'); }
            w.flush();
        }
    }

    private static void writeGori(Path gori, long chr1Vfp, long chr2Vfp) throws Exception {
        Files.writeString(gori,
                "## fileformat=GORIv2\n" +
                "chr1\t0\t" + chr1Vfp + "\n" +
                "chr2\t0\t" + chr2Vfp + "\n");
    }

    private static List<String> drainPartition(Partition p) {
        List<String> out = new ArrayList<>();
        try (CloseableBatchIterator it = p.scan(List.of())) {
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
