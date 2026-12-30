package org.gorpipe.gornew;

import htsjdk.samtools.util.BlockCompressedOutputStream;
import org.gorpipe.gornew.adapters.GordDictionaryDataSource;
import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.Partition;
import org.gorpipe.gornew.api.RecordBatch;
import org.junit.After;
import org.junit.Test;

import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;

/**
 * Regression test for GordDictionaryDataSource entries whose underlying source has more than one
 * partition. A local .gorz with a .gori companion partitions per chromosome, and the dictionary
 * entry used to read only partitions().get(0) — silently dropping every chromosome but the first.
 */
public class GordEntryPartitionTest {

    private Path dir;

    @After
    public void tearDown() throws Exception {
        if (dir == null) return;
        try (var walk = Files.walk(dir)) {
            walk.sorted((a, b) -> b.getNameCount() - a.getNameCount()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (Exception ignored) {}
            });
        }
    }

    @Test
    public void dictionaryEntryReadsEveryPartitionOfItsSource() throws Exception {
        dir = Files.createTempDirectory("gord-multi-");
        writeGorzWithGori(dir.resolve("a.gorz"), "A");
        writeGorzWithGori(dir.resolve("b.gorz"), "B");

        Path gord = dir.resolve("d.gord");
        Files.writeString(gord, "a.gorz\tpn1\nb.gorz\tpn2\n");

        GordDictionaryDataSource src = new GordDictionaryDataSource(gord);
        List<Partition> parts = src.partitions();
        assertEquals(2, parts.size());

        // Each entry holds chr1 (2 rows) and chr2 (2 rows).
        List<String> first = drain(parts.get(0));
        assertEquals(4, first.size());
        assertEquals("chr1\t100\tA", first.get(0));
        assertEquals("chr1\t200\tA", first.get(1));
        assertEquals("chr2\t50\tA", first.get(2));
        assertEquals("chr2\t150\tA", first.get(3));

        List<String> second = drain(parts.get(1));
        assertEquals(4, second.size());
        assertEquals("chr2\t150\tB", second.get(3));
    }

    @Test
    public void dictionaryEntryHonoursProjection() throws Exception {
        dir = Files.createTempDirectory("gord-proj-");
        writeGorzWithGori(dir.resolve("a.gorz"), "A");
        Path gord = dir.resolve("d.gord");
        Files.writeString(gord, "a.gorz\tpn1\n");

        List<Partition> parts = new GordDictionaryDataSource(gord).partitions();
        List<String> rows = new ArrayList<>();
        try (CloseableBatchIterator it = parts.get(0).scan(List.of("Chrom"))) {
            while (it.hasNext()) {
                RecordBatch b = it.next();
                assertEquals(1, b.schema().size());
                for (int r = 0; r < b.rowCount(); r++) rows.add(b.column(0).getString(r));
            }
        }
        assertEquals(List.of("chr1", "chr1", "chr2", "chr2"), rows);
    }

    // --- helpers ---

    /** Writes a two-chromosome .gorz plus a .gori index, so the source partitions per chromosome. */
    private static void writeGorzWithGori(Path gorz, String tag) throws Exception {
        long chr1Vfp;
        long chr2Vfp;
        try (BlockCompressedOutputStream out = new BlockCompressedOutputStream(gorz.toFile())) {
            Writer w = new OutputStreamWriter(out, StandardCharsets.UTF_8);
            w.write("#Chrom\tPos\tTag\n");
            w.flush();
            out.flush();
            chr1Vfp = out.getFilePointer();
            w.write("chr1\t100\t" + tag + "\n");
            w.write("chr1\t200\t" + tag + "\n");
            w.flush();
            out.flush();
            chr2Vfp = out.getFilePointer();
            w.write("chr2\t50\t" + tag + "\n");
            w.write("chr2\t150\t" + tag + "\n");
            w.flush();
        }
        Files.writeString(gorz.resolveSibling(gorz.getFileName() + ".gori"),
                "## fileformat=GORIv2\nchr1\t0\t" + chr1Vfp + "\nchr2\t0\t" + chr2Vfp + "\n");
    }

    private static List<String> drain(Partition p) {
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
