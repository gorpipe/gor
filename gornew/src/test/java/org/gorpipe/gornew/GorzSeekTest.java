package org.gorpipe.gornew;

import htsjdk.samtools.util.BlockCompressedInputStream;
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
            long chr2Vfp = writeGorzAndReturnChr2Vfp(gorz);
            writeGori(gori, chr2Vfp);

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
            long chr2Vfp = writeGorzAndReturnChr2Vfp(gorz);
            writeGori(gori, chr2Vfp);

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

    // --- helpers ---

    /** Writes chr1 rows, records VFP before writing chr2 rows, returns chr2 VFP. */
    private static long writeGorzAndReturnChr2Vfp(Path path) throws Exception {
        long chr2Vfp;
        try (BlockCompressedOutputStream out = new BlockCompressedOutputStream(path.toFile())) {
            Writer w = new OutputStreamWriter(out, StandardCharsets.UTF_8);
            w.write("#Chrom\tPos\tRef\n");
            w.write("chr1\t100\tA\n");
            w.write("chr1\t200\tC\n");
            w.flush();
            out.flush();
            chr2Vfp = out.getFilePointer();
            w.write("chr2\t50\tT\n");
            w.write("chr2\t150\tG\n");
            w.flush();
        }
        return chr2Vfp;
    }

    private static void writeBgzf(Path path, List<String> lines) throws Exception {
        try (BlockCompressedOutputStream out = new BlockCompressedOutputStream(path.toFile())) {
            Writer w = new OutputStreamWriter(out, StandardCharsets.UTF_8);
            for (String l : lines) { w.write(l); w.write('\n'); }
            w.flush();
        }
    }

    private static void writeGori(Path gori, long chr2Vfp) throws Exception {
        Files.writeString(gori,
                "## fileformat=GORIv2\n" +
                "chr1\t0\t0\n" +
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
