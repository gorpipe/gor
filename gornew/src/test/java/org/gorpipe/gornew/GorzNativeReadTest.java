package org.gorpipe.gornew;

import org.gorpipe.gor.binsearch.GorIndexType;
import org.gorpipe.gor.binsearch.GorZipLexOutputStream;
import org.gorpipe.gor.binsearch.GorzSeekableIterator;
import org.gorpipe.gor.driver.adapters.StreamSourceSeekableFile;
import org.gorpipe.gor.driver.providers.stream.sources.file.FileSource;
import org.gorpipe.gor.model.Row;
import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.DataSource;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.ExecutionContext;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.RowModel;
import org.gorpipe.gornew.api.RowModels;
import org.gorpipe.gornew.arrow.ArrowRowModel;
import org.gorpipe.gornew.execution.SimpleContext;
import org.gorpipe.gornew.optimizer.Optimizer;
import org.gorpipe.gornew.parser.QueryParser;
import org.gorpipe.gornew.physical.PhysicalPlan;
import org.gorpipe.gornew.planner.QueryPlanner;
import org.gorpipe.gornew.sources.GorzNativeDataSource;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Reading real GORZ natively, without the old-engine adapter.
 *
 * The old engine's own reader is the ground truth in every case here: gornew is only allowed to
 * read this format if it produces exactly what {@link GorzSeekableIterator} produces from the same
 * file, including on the parts of the format that are easy to get wrong — zstd blocks, non-ASCII
 * text inside a compressed block, and rows that straddle a block boundary.
 */
public class GorzNativeReadTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void readsWhatTheOldEngineReads() throws Exception {
        Path gorz = writeGorz("plain.gorz", rows(5000), false, false);

        assertEquals(readWithOldEngine(gorz), readNatively(gorz, RowModels.defaultModel()));
    }

    @Test
    public void spansManyBlocks() throws Exception {
        // A block holds 32KB of text, so this is thousands of rows across dozens of blocks — the
        // case where a row can straddle the boundary between two of them.
        Path gorz = writeGorz("big.gorz", rows(60_000), false, false);

        List<String> expected = readWithOldEngine(gorz);
        assertTrue("expected several blocks", blockCount(gorz) > 10);
        assertEquals(60_000, expected.size());
        assertEquals(expected, readNatively(gorz, RowModels.defaultModel()));
    }

    @Test
    public void readsZstdBlocks() throws Exception {
        Path gorz = writeGorz("zstd.gorz", rows(5000), true, false);

        // The marker byte, not the extension, is what says which codec a block used.
        assertEquals(readWithOldEngine(gorz), readNatively(gorz, RowModels.defaultModel()));
    }

    @Test
    public void nonAsciiInsideABlockSurvives() throws Exception {
        List<String> rows = new ArrayList<>();
        for (int i = 0; i < 2000; i++) {
            rows.add("chr1\t" + (100 + i) + "\tnaïve-変異体-" + i + "\tGrüße-" + i);
        }
        Path gorz = writeGorz("utf.gorz", rows, false, false);

        assertEquals(readWithOldEngine(gorz), readNatively(gorz, RowModels.defaultModel()));
    }

    @Test
    public void bothRowModelsReadTheSameRows() throws Exception {
        Path gorz = writeGorz("models.gorz", rows(5000), false, false);

        ArrowRowModel arrow = new ArrowRowModel();
        try {
            assertEquals(readNatively(gorz, RowModels.defaultModel()), readNatively(gorz, arrow));
        } finally {
            arrow.close();
        }
    }

    @Test
    public void projectionReadsOnlyTheColumnsAsked() throws Exception {
        Path gorz = writeGorz("proj.gorz", rows(10), false, false);
        DataSource src = new GorzNativeDataSource(gorz);

        List<String> out = new ArrayList<>();
        try (CloseableBatchIterator it = src.partitions().get(0)
                .scan(List.of("Chrom", "Ref"), RowModels.defaultModel())) {
            while (it.hasNext()) {
                try (RecordBatch b = it.next()) {
                    assertEquals(2, b.schema().size());
                    out.addAll(render(b));
                }
            }
        }
        assertEquals("chr1\tA", out.get(0));
        assertEquals(10, out.size());
    }

    @Test
    public void schemaComesFromTheHeaderAndTypesPosByName() throws Exception {
        Path gorz = writeGorz("schema.gorz", rows(10), false, false);

        var schema = new GorzNativeDataSource(gorz).schema();
        assertEquals(List.of("Chrom", "Pos", "Ref", "Alt"),
                schema.fields().stream().map(f -> f.name()).toList());
        // GORZ carries no ##types pragma, so only Pos is typed, from its name — as in old gorpipe.
        assertEquals(List.of(DataType.STRING, DataType.INT, DataType.STRING, DataType.STRING),
                schema.fields().stream().map(f -> f.type()).toList());
        assertTrue(schema.genomicOrdered());
    }

    @Test
    public void theQueryEngineRoutesGorzToThisReader() throws Exception {
        Path root = tmp.getRoot().toPath();
        writeGorz("routed.gorz", rows(200), false, false);

        try (SimpleContext ctx = new SimpleContext(root, 1, "gorz-native")) {
            DataSource opened = ctx.open(root.resolve("routed.gorz").toString());
            assertTrue("expected the native reader, got " + opened.getClass().getName(),
                    opened instanceof GorzNativeDataSource);

            assertEquals(200, collect(ctx, "gor " + root.resolve("routed.gorz")).size());
        }
    }

    @Test
    public void gornewsOwnWriteOutputIsReadNatively() throws Exception {
        Path root = tmp.getRoot().toPath();
        Files.writeString(root.resolve("in.gor"),
                "##types:S,I,S,S\n#Chrom\tPos\tRef\tAlt\nchr1\t100\tA\tG\nchr2\t50\tC\tT\n");

        try (SimpleContext ctx = new SimpleContext(root, 1, "gorz-native")) {
            collect(ctx, "gor in.gor | write out.gorz");
        }
        Path out = root.resolve("out.gorz");
        assertTrue(GorzNativeDataSource.isReadable(out));

        try (SimpleContext ctx = new SimpleContext(root, 1, "gorz-native")) {
            assertEquals(List.of("chr1\t100\tA\tG", "chr2\t50\tC\tT"),
                    collect(ctx, "gor " + out));
        }
    }

    @Test
    public void aColumnEncodedGorzIsLeftToTheAdapter() throws Exception {
        // Column encoding writes a lookup map after the header, which this reader does not
        // implement. It must decline the file rather than misread it.
        Path gorz = writeGorz("cols.gorz", rows(500), false, true);

        assertFalse(GorzNativeDataSource.isReadable(gorz));

        // The engine still reads it, through the adapter.
        Path root = tmp.getRoot().toPath();
        try (SimpleContext ctx = new SimpleContext(root, 1, "gorz-native")) {
            assertEquals(500, collect(ctx, "gor " + gorz).size());
        }
    }

    @Test
    public void aBgzfGorzStillGoesToTheBgzfReader() throws Exception {
        Path bgzf = tmp.getRoot().toPath().resolve("bgzf.gorz");
        try (var out = new htsjdk.samtools.util.BlockCompressedOutputStream(bgzf.toFile())) {
            out.write("#Chrom\tPos\tRef\n##types:S,I,S\nchr1\t100\tA\n"
                    .getBytes(StandardCharsets.UTF_8));
        }
        assertFalse("BGZF is not this reader's format", GorzNativeDataSource.isReadable(bgzf));
    }

    // --- helpers ---

    private static List<String> rows(int n) {
        List<String> rows = new ArrayList<>(n);
        String[] bases = {"A", "C", "G", "T"};
        int pos = 100;
        for (int i = 0; i < n; i++) {
            pos += 1 + (i % 7);
            rows.add("chr1\t" + pos + "\t" + bases[i % 4] + "\t" + bases[(i + 1) % 4]);
        }
        return rows;
    }

    /** Writes a GORZ file with the old engine's own writer, which defines the format. */
    private Path writeGorz(String name, List<String> rows, boolean zstd, boolean columnEncoded)
            throws IOException {
        Path out = tmp.getRoot().toPath().resolve(name);
        String previous = System.getProperty("gor.compression.useZStd");
        if (zstd) System.setProperty("gor.compression.useZStd", "true");
        try (GorZipLexOutputStream w = new GorZipLexOutputStream(
                out.toString(), false, columnEncoded, false, false, GorIndexType.NONE)) {
            w.setHeader("Chrom\tPos\tRef\tAlt");
            for (String row : rows) w.write(row);
        } finally {
            if (zstd) {
                if (previous == null) System.clearProperty("gor.compression.useZStd");
                else System.setProperty("gor.compression.useZStd", previous);
            }
        }
        return out;
    }

    private static int blockCount(Path gorz) throws IOException {
        // Every block is one line, and the first line is the header.
        try (var lines = Files.lines(gorz, StandardCharsets.ISO_8859_1)) {
            return (int) lines.count() - 1;
        }
    }

    private static List<String> readWithOldEngine(Path path) {
        List<String> rows = new ArrayList<>();
        try (GorzSeekableIterator it = new GorzSeekableIterator(
                new StreamSourceSeekableFile(new FileSource(path.toString())))) {
            while (it.hasNext()) {
                Row r = it.next();
                rows.add(r.getAllCols().toString());
            }
        }
        return rows;
    }

    @Test
    public void manyScansAtOnceEachReadTheirBlocksInOrder() throws Exception {
        // Blocks are inflated on a pool every scan shares, several at a time, and must still come
        // out in file order: each scan here is checked row for row against the old engine while
        // the others compete for the same threads.
        Path gorz = writeGorz("shared.gorz", rows(60_000), false, false);
        Path zstd = writeGorz("shared-zstd.gorz", rows(60_000), true, false);
        assertTrue(blockCount(gorz) > 10 && blockCount(zstd) > 10);
        List<String> expected = readWithOldEngine(gorz);
        List<String> expectedZstd = readWithOldEngine(zstd);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(6);
        try {
            List<java.util.concurrent.Future<Boolean>> runs = new ArrayList<>();
            for (int i = 0; i < 12; i++) {
                boolean useZstd = i % 3 == 0;
                RowModel model = i % 2 == 0 ? RowModels.defaultModel() : new ArrowRowModel();
                runs.add(pool.submit(() -> useZstd
                        ? expectedZstd.equals(readNatively(zstd, model))
                        : expected.equals(readNatively(gorz, model))));
            }
            for (var run : runs) assertTrue("a concurrent scan read rows out of order", run.get());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    public void aCorruptBlockPartWayFailsTheScan() throws Exception {
        // A block inflated on the pool that turns out to be corrupt must fail the scan where it
        // is reached, not be skipped and not hang the parser waiting for it.
        Path gorz = writeGorz("corrupt.gorz", rows(40_000), false, false);
        List<String> lines = Files.readAllLines(gorz, StandardCharsets.ISO_8859_1);
        assertTrue(lines.size() > 10);
        String block = lines.get(8);
        int payload = block.indexOf('\t', block.indexOf('\t') + 1) + 2;
        lines.set(8, block.substring(0, payload) + "AAAAAAAAAAAAAAAAAAAA");
        Files.write(gorz, lines, StandardCharsets.ISO_8859_1);

        IllegalStateException failure = org.junit.Assert.assertThrows(IllegalStateException.class,
                () -> readNatively(gorz, RowModels.defaultModel()));
        assertEquals("Corrupt GORZ block", failure.getMessage());
    }

    @Test
    public void aScanAbandonedPartWayLeavesNoInflaterBehind() throws Exception {
        // Blocks are read ahead of the parser on a thread of its own. A query that stops early —
        // top, or a consumer that throws — must not leave that thread reading a file nobody is
        // listening to.
        Path gorz = writeGorz("abandoned.gorz", rows(60_000), false, false);
        DataSource src = new GorzNativeDataSource(gorz);
        try (CloseableBatchIterator it = src.partitions().get(0).scan(List.of(),
                RowModels.defaultModel())) {
            // Reading ahead starts with the second block, which four batches reach; the file
            // holds far more.
            for (int i = 0; i < 4 && it.hasNext(); i++) it.next().close();
            assertTrue("expected the inflater to have started", inflaterThreads() > 0);
        }
        assertEquals("inflater still running after close", 0, inflaterThreads());
    }

    /** How many GORZ reading-ahead threads are alive right now; the shared pool's are not counted. */
    private static int inflaterThreads() {
        Thread[] all = new Thread[Thread.activeCount() * 2 + 16];
        int n = Thread.enumerate(all);
        int found = 0;
        for (int i = 0; i < n; i++) {
            if (all[i] != null && all[i].getName().startsWith("gornew-gorz-read")
                    && all[i].isAlive()) {
                found++;
            }
        }
        return found;
    }

    private static List<String> readNatively(Path path, RowModel model) {
        DataSource src = new GorzNativeDataSource(path);
        List<String> out = new ArrayList<>();
        try (CloseableBatchIterator it = src.partitions().get(0).scan(List.of(), model)) {
            while (it.hasNext()) {
                try (RecordBatch b = it.next()) {
                    out.addAll(render(b));
                }
            }
        }
        return out;
    }

    private static List<String> collect(ExecutionContext ctx, String query) {
        var logical = new QueryParser(ctx).parse(query);
        PhysicalPlan physical = new QueryPlanner().plan(Optimizer.defaults().optimize(logical));
        List<String> out = new ArrayList<>();
        try (CloseableBatchIterator it = physical.execute(ctx)) {
            while (it.hasNext()) {
                try (RecordBatch b = it.next()) {
                    out.addAll(render(b));
                }
            }
        }
        return out;
    }

    private static List<String> render(RecordBatch b) {
        List<String> out = new ArrayList<>(b.rowCount());
        StringBuilder sb = new StringBuilder();
        for (int r = 0; r < b.rowCount(); r++) {
            sb.setLength(0);
            for (int c = 0; c < b.schema().size(); c++) {
                if (c > 0) sb.append('\t');
                b.column(c).appendTo(sb, r);
            }
            out.add(sb.toString());
        }
        return out;
    }
}
