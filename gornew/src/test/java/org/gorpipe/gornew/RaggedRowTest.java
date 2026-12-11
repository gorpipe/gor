package org.gorpipe.gornew;

import htsjdk.samtools.util.BlockCompressedOutputStream;
import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.Partition;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.sources.GorFileDataSource;
import org.gorpipe.gornew.sources.GorzFileDataSource;
import org.junit.Test;

import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Regression tests for ragged and blank lines in native readers. Before the fix, a line with
 * fewer tabs than the header declared made {@code splitTsv} call
 * {@code substring(from, to)} with {@code from > to}, throwing StringIndexOutOfBoundsException.
 */
public class RaggedRowTest {

    @Test
    public void gorFileWithShortRowReadsMissingColumnsAsNull() throws Exception {
        Path gor = Files.createTempFile("ragged-", ".gor");
        try {
            Files.writeString(gor, String.join("\n",
                    "#Chrom\tPos\tRef\tAlt",
                    "chr1\t100\tA\tT",
                    "chr1\t200",
                    "chr1\t300\tG\tC") + "\n");

            List<List<String>> rows = drain(new GorFileDataSource(gor).partitions().get(0));
            assertEquals(3, rows.size());
            assertEquals(List.of("chr1", "100", "A", "T"), rows.get(0));
            // Missing Ref/Alt come back as null, rendered here as the empty string.
            assertEquals(List.of("chr1", "200", "", ""), rows.get(1));
            assertEquals(List.of("chr1", "300", "G", "C"), rows.get(2));
        } finally {
            Files.deleteIfExists(gor);
        }
    }

    @Test
    public void gorFileWithBlankLinesSkipsThem() throws Exception {
        Path gor = Files.createTempFile("blank-", ".gor");
        try {
            // Blank line in the middle and a trailing newline producing a final empty line.
            Files.writeString(gor, "#Chrom\tPos\tRef\nchr1\t100\tA\n\nchr1\t200\tC\n\n");

            List<List<String>> rows = drain(new GorFileDataSource(gor).partitions().get(0));
            assertEquals(2, rows.size());
            assertEquals(List.of("chr1", "100", "A"), rows.get(0));
            assertEquals(List.of("chr1", "200", "C"), rows.get(1));
        } finally {
            Files.deleteIfExists(gor);
        }
    }

    @Test
    public void gorFileWithOnlyHeaderYieldsNoRows() throws Exception {
        Path gor = Files.createTempFile("headeronly-", ".gor");
        try {
            Files.writeString(gor, "#Chrom\tPos\tRef\n");
            try (CloseableBatchIterator it = new GorFileDataSource(gor).partitions().get(0).scan(List.of())) {
                assertFalse(it.hasNext());
            }
        } finally {
            Files.deleteIfExists(gor);
        }
    }

    @Test
    public void gorzSeekPartitionWithShortRowReadsMissingColumnsAsNull() throws Exception {
        Path gorz = Files.createTempFile("ragged-", ".gorz");
        Path gori = gorz.resolveSibling(gorz.getFileName() + ".gori");
        try {
            long chr1Vfp;
            try (BlockCompressedOutputStream out = new BlockCompressedOutputStream(gorz.toFile())) {
                Writer w = new OutputStreamWriter(out, StandardCharsets.UTF_8);
                w.write("#Chrom\tPos\tRef\tAlt\n");
                w.flush();
                out.flush();
                chr1Vfp = out.getFilePointer();
                w.write("chr1\t100\tA\tT\n");
                w.write("chr1\t200\n");
                w.flush();
            }
            Files.writeString(gori, "## fileformat=GORIv2\nchr1\t0\t" + chr1Vfp + "\n");

            List<Partition> parts = new GorzFileDataSource(gorz).partitions();
            assertEquals(1, parts.size());
            List<List<String>> rows = drain(parts.get(0));
            assertEquals(2, rows.size());
            assertEquals(List.of("chr1", "100", "A", "T"), rows.get(0));
            assertEquals(List.of("chr1", "200", "", ""), rows.get(1));
        } finally {
            Files.deleteIfExists(gorz);
            Files.deleteIfExists(gori);
        }
    }

    @Test
    public void gorzSeekPartitionSkipsBlankLines() throws Exception {
        Path gorz = Files.createTempFile("blank-", ".gorz");
        Path gori = gorz.resolveSibling(gorz.getFileName() + ".gori");
        try {
            long chr1Vfp;
            try (BlockCompressedOutputStream out = new BlockCompressedOutputStream(gorz.toFile())) {
                Writer w = new OutputStreamWriter(out, StandardCharsets.UTF_8);
                w.write("#Chrom\tPos\tRef\n");
                w.flush();
                out.flush();
                chr1Vfp = out.getFilePointer();
                w.write("chr1\t100\tA\n");
                w.write("\n");
                w.write("chr1\t200\tC\n");
                w.flush();
            }
            Files.writeString(gori, "## fileformat=GORIv2\nchr1\t0\t" + chr1Vfp + "\n");

            List<List<String>> rows = drain(new GorzFileDataSource(gorz).partitions().get(0));
            assertEquals(2, rows.size());
            assertEquals(List.of("chr1", "100", "A"), rows.get(0));
            assertEquals(List.of("chr1", "200", "C"), rows.get(1));
        } finally {
            Files.deleteIfExists(gorz);
            Files.deleteIfExists(gori);
        }
    }

    /** A short row must mark the missing columns null, not leave them non-null-but-empty. */
    @Test
    public void missingColumnsAreMarkedNull() throws Exception {
        Path gor = Files.createTempFile("nulls-", ".gor");
        try {
            Files.writeString(gor, "#Chrom\tPos\tRef\nchr1\t100\n");
            try (CloseableBatchIterator it = new GorFileDataSource(gor).partitions().get(0).scan(List.of())) {
                assertTrue(it.hasNext());
                RecordBatch b = it.next();
                assertEquals(1, b.rowCount());
                assertFalse(b.column(0).isNull(0));
                assertFalse(b.column(1).isNull(0));
                assertTrue(b.column(2).isNull(0));
            }
        } finally {
            Files.deleteIfExists(gor);
        }
    }

    // --- helpers ---

    private static List<List<String>> drain(Partition p) {
        List<List<String>> out = new ArrayList<>();
        try (CloseableBatchIterator it = p.scan(List.of())) {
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
