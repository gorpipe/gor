package org.gorpipe.gornew;

import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.RowModels;
import org.gorpipe.gornew.execution.SimpleContext;
import org.gorpipe.gornew.optimizer.Optimizer;
import org.gorpipe.gornew.parser.QueryParser;
import org.gorpipe.gornew.physical.PhysicalPlan;
import org.gorpipe.gornew.planner.QueryPlanner;
import org.gorpipe.gornew.arrow.ArrowFileDataSource;
import org.gorpipe.gornew.sources.GorzNativeDataSource;
import org.gorpipe.gornew.sources.TsvFileDataSource;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Range lookups, one after another against the same file.
 *
 * A single {@code -p} query is covered elsewhere; what this is about is doing it repeatedly, which
 * is what a service answering queries does and what shakes out state that leaks between reads — a
 * source reused across queries, an index consulted once, a reader left part way through. Each
 * range is required to return exactly the rows a full scan filtered to the same bounds returns,
 * in every format and under every row model, and to keep returning them when asked again.
 *
 * The formats matter here because they seek differently, or rather do not: only a source that
 * accepts a range pushes it down, and the native readers currently answer a range by reading the
 * file and discarding what falls outside. That is a performance question, measured by the seek
 * case in the benchmark suite, not a correctness one — these tests pin the answers so that
 * teaching the readers to seek cannot quietly change them.
 */
public class MultipleSeeksTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static final List<String> RANGES = List.of(
            "chr1:1000-2000",
            "chr1:5000-6000",
            "chr2:1000-2000",
            "chr2:9000-9500",
            "chr3:1-100000",
            "chr1:0-1",
            "chr9:1000-2000");

    private Path root;

    @Before
    public void writeFixture() throws IOException {
        root = tmp.getRoot().toPath();
        StringBuilder gor = new StringBuilder("##types:S,I,S,I\n#Chrom\tPos\tGene\tCount\n");
        for (String chrom : List.of("chr1", "chr2", "chr3")) {
            for (int pos = 500; pos <= 10000; pos += 500) {
                gor.append(chrom).append('\t').append(pos)
                        .append("\tGENE").append(pos % 3).append('\t').append(pos / 10).append('\n');
            }
        }
        Files.writeString(root.resolve("in.gor"), gor.toString());

        // The same rows in the other two formats, written by the engine itself.
        try (SimpleContext ctx = new SimpleContext(root, 1, "seeks")) {
            run(ctx, "gor in.gor | write in.gorz");
        }
        try (SimpleContext ctx = new SimpleContext(root, 1, "seeks")) {
            run(ctx, "gor in.gor | write in.arrow");
        }
    }

    @Test
    public void everyRangeReturnsWhatAFilteredScanReturns() {
        for (String format : List.of("gor", "gorz", "arrow")) {
            for (String model : RowModels.names()) {
                for (String range : RANGES) {
                    List<String> expected = filteredScan(range, format, model);
                    assertEquals("range " + range + " on " + format + " under " + model,
                            expected, seek(range, format, model));
                }
            }
        }
    }

    @Test
    public void everyModelAgreesOnEveryRange() {
        for (String format : List.of("gor", "gorz", "arrow")) {
            for (String range : RANGES) {
                List<String> reference = seek(range, format, RowModels.names().get(0));
                for (String model : RowModels.names()) {
                    assertEquals("range " + range + " on " + format + " under " + model,
                            reference, seek(range, format, model));
                }
            }
        }
    }

    @Test
    public void everyFormatAgreesOnEveryRange() {
        for (String range : RANGES) {
            List<String> reference = seek(range, "gor", "heap");
            assertEquals("gorz differs on " + range, reference, seek(range, "gorz", "heap"));
            assertEquals("arrow differs on " + range, reference, seek(range, "arrow", "heap"));
        }
    }

    @Test
    public void seekingRepeatedlyInOneSessionIsStable() {
        // The hazard this is for: a source held across queries, or a reader left part way through
        // the file, would make the second answer differ from the first.
        for (String format : List.of("gor", "gorz", "arrow")) {
            for (String model : RowModels.names()) {
                try (SimpleContext ctx = new SimpleContext(root, 1, "seeks")) {
                    ctx.setRowModel(RowModels.require(model));
                    List<List<String>> firstPass = new ArrayList<>();
                    for (String range : RANGES) {
                        firstPass.add(collect(ctx, query(range, format)));
                    }
                    for (int i = 0; i < RANGES.size(); i++) {
                        assertEquals("second pass differs for " + RANGES.get(i)
                                        + " on " + format + " under " + model,
                                firstPass.get(i), collect(ctx, query(RANGES.get(i), format)));
                    }
                    // Interleaved, in case order is what matters rather than repetition.
                    for (int i = RANGES.size() - 1; i >= 0; i--) {
                        assertEquals("reverse pass differs for " + RANGES.get(i),
                                firstPass.get(i), collect(ctx, query(RANGES.get(i), format)));
                    }
                }
            }
        }
    }

    @Test
    public void aRangeWithNoRowsReturnsNothingAndDoesNotDisturbTheNext() {
        for (String format : List.of("gor", "gorz", "arrow")) {
            try (SimpleContext ctx = new SimpleContext(root, 1, "seeks")) {
                assertEquals(List.of(), collect(ctx, query("chr2:20000-30000", format)));
                assertFalse("a real range after an empty one must still return rows",
                        collect(ctx, query("chr2:1000-2000", format)).isEmpty());
                // A chromosome that is not in the file at all.
                assertEquals(List.of(), collect(ctx, query("chrY:1-1000", format)));
                assertFalse(collect(ctx, query("chr1:1000-2000", format)).isEmpty());
            }
        }
    }

    @Test
    public void aRangeOnGorzSkipsBlocksInsteadOfReadingThemAll() throws IOException {
        // Enough rows for many blocks, so skipping is visible rather than incidental.
        StringBuilder gor = new StringBuilder("##types:S,I,S\n#Chrom\tPos\tNote\n");
        for (String chrom : List.of("chr1", "chr2", "chr3")) {
            for (int pos = 1000; pos < 200000; pos += 20) {
                gor.append(chrom).append('\t').append(pos).append("\tsome padding text\n");
            }
        }
        Files.writeString(root.resolve("big.gor"), gor.toString());
        try (SimpleContext ctx = new SimpleContext(root, 1, "seeks")) {
            run(ctx, "gor big.gor | write big.gorz");
        }

        GorzNativeDataSource.resetBlocksDecompressed();
        try (SimpleContext ctx = new SimpleContext(root, 1, "seeks")) {
            collect(ctx, "gor big.gorz");
        }
        long whole = GorzNativeDataSource.blocksDecompressed();

        GorzNativeDataSource.resetBlocksDecompressed();
        List<String> rows;
        try (SimpleContext ctx = new SimpleContext(root, 1, "seeks")) {
            rows = collect(ctx, "gor -p chr2:100000-100200 big.gorz");
        }
        long ranged = GorzNativeDataSource.blocksDecompressed();

        assertEquals(11, rows.size());
        assertTrue("a whole-file scan should touch many blocks, saw " + whole, whole > 20);
        // The range covers a couple of blocks at most; the rest are decided on their key alone.
        assertTrue("a range decompressed " + ranged + " of " + whole + " blocks",
                ranged <= 3);
    }

    @Test
    public void aRangeOnPlainTextSeeksInsteadOfReadingEveryLine() throws IOException {
        StringBuilder gor = new StringBuilder("##types:S,I,S\n#Chrom\tPos\tNote\n");
        int lines = 0;
        for (String chrom : List.of("chr1", "chr2", "chr3")) {
            for (int pos = 1000; pos < 200000; pos += 20) {
                gor.append(chrom).append('\t').append(pos).append("\tsome padding text\n");
                lines++;
            }
        }
        Files.writeString(root.resolve("big.gor"), gor.toString());

        TsvFileDataSource.resetLinesRead();
        try (SimpleContext ctx = new SimpleContext(root, 1, "seeks")) {
            collect(ctx, "gor big.gor");
        }
        long whole = TsvFileDataSource.linesRead();

        TsvFileDataSource.resetLinesRead();
        List<String> rows;
        try (SimpleContext ctx = new SimpleContext(root, 1, "seeks")) {
            rows = collect(ctx, "gor -p chr2:100000-100200 big.gor");
        }
        long ranged = TsvFileDataSource.linesRead();

        assertEquals(11, rows.size());
        assertEquals("the whole file is " + lines + " lines", lines, whole);
        // Bisection lands on the range and stops just past it, so a lookup reads a handful of
        // lines out of tens of thousands rather than all of them.
        assertTrue("a range read " + ranged + " of " + whole + " lines", ranged < 100);
    }

    @Test
    public void aRangeOnAnArrowFileSkipsBatchesInsteadOfLoadingThemAll() throws IOException {
        StringBuilder gor = new StringBuilder("##types:S,I,S\n#Chrom\tPos\tNote\n");
        for (String chrom : List.of("chr1", "chr2", "chr3")) {
            for (int pos = 1000; pos < 200000; pos += 20) {
                gor.append(chrom).append('\t').append(pos).append("\tsome padding text\n");
            }
        }
        Files.writeString(root.resolve("big.gor"), gor.toString());
        try (SimpleContext ctx = new SimpleContext(root, 1, "seeks")) {
            run(ctx, "gor big.gor | write big.arrow");
        }

        ArrowFileDataSource.resetBatchesLoaded();
        try (SimpleContext ctx = new SimpleContext(root, 1, "seeks")) {
            collect(ctx, "gor big.arrow");
        }
        long whole = ArrowFileDataSource.batchesLoaded();

        ArrowFileDataSource.resetBatchesLoaded();
        List<String> rows;
        try (SimpleContext ctx = new SimpleContext(root, 1, "seeks")) {
            rows = collect(ctx, "gor -p chr2:100000-100200 big.arrow");
        }
        long ranged = ArrowFileDataSource.batchesLoaded();

        assertEquals(11, rows.size());
        assertTrue("a whole-file scan should load many batches, saw " + whole, whole > 20);
        assertTrue("a range loaded " + ranged + " of " + whole + " batches", ranged <= 2);
    }

    @Test
    public void aRangeOnAnArrowFileConvertsOnlyItsOwnRowsIntoAnotherModel() throws IOException {
        // Batches of thousands of rows, ranges that start and stop inside them and cross from
        // one to the next. A model other than Arrow copies every cell it is handed, so a range
        // should hand it the rows it covers rather than every batch it touches.
        StringBuilder gor = new StringBuilder("##types:S,I,S,D\n#Chrom\tPos\tNote\tScore\n");
        for (String chrom : List.of("chr1", "chr2", "chr3")) {
            for (int pos = 1000; pos < 200000; pos += 20) {
                gor.append(chrom).append('\t').append(pos).append("\tpad").append(pos % 7)
                        .append('\t').append(pos / 8.0).append('\n');
            }
        }
        Files.writeString(root.resolve("many.gor"), gor.toString());
        try (SimpleContext ctx = new SimpleContext(root, 1, "seeks")) {
            run(ctx, "gor many.gor | write many.arrow");
        }
        List<String> ranges = List.of("chr2:100000-100200", "chr1:1-1500", "chr3:199000-300000",
                "chr2:1-200000", "chr2:150010-150019", "chr4:1-10");
        for (String model : RowModels.names()) {
            for (String range : ranges) {
                List<String> expected;
                try (SimpleContext ctx = new SimpleContext(root, 1, "seeks")) {
                    ctx.setRowModel(RowModels.require(model));
                    expected = within(collect(ctx, "gor many.gor"), range);
                }
                ArrowFileDataSource.resetRowsConverted();
                List<String> rows;
                try (SimpleContext ctx = new SimpleContext(root, 1, "seeks")) {
                    ctx.setRowModel(RowModels.require(model));
                    rows = collect(ctx, "gor -p " + range + " many.arrow");
                }
                assertEquals(range + " under " + model, expected, rows);
                if (!model.equals("arrow")) {
                    assertEquals("rows converted for " + range + " under " + model,
                            rows.size(), ArrowFileDataSource.rowsConverted());
                }
            }
        }
    }

    @Test
    public void aRangeOnAnArrowFileWithoutRecordedBoundsStopsReadingPastIt() throws IOException {
        // No spans in the footer, so every batch is a candidate; reading still ends at the first
        // row past the range rather than at the end of the file.
        Path plain = root.resolve("nobounds-many.arrow");
        org.gorpipe.gornew.api.Schema schema = org.gorpipe.gornew.api.Schema.of(List.of(
                new org.gorpipe.gornew.api.Field("Chrom", org.gorpipe.gornew.api.DataType.STRING),
                new org.gorpipe.gornew.api.Field("Pos", org.gorpipe.gornew.api.DataType.INT)));
        try (org.gorpipe.gornew.arrow.ArrowFileSink sink =
                     new org.gorpipe.gornew.arrow.ArrowFileSink(plain, schema)) {
            for (int b = 0; b < 20; b++) {
                String[] chroms = new String[100];
                int[] pos = new int[100];
                for (int r = 0; r < 100; r++) {
                    chroms[r] = "chr1";
                    pos[r] = b * 1000 + r * 10 + 1;
                }
                sink.write(org.gorpipe.gornew.api.RecordBatch.of(schema,
                        List.of((org.gorpipe.gornew.api.ColumnVector)
                                        new org.gorpipe.gornew.api.StringColumn(chroms),
                                new org.gorpipe.gornew.api.IntColumn(pos)),
                        100));
            }
        }
        for (String model : RowModels.names()) {
            ArrowFileDataSource.resetBatchesLoaded();
            try (SimpleContext ctx = new SimpleContext(root, 1, "seeks")) {
                ctx.setRowModel(RowModels.require(model));
                List<String> rows = collect(ctx, "gor -p chr1:2001-2051 " + plain);
                assertEquals(model, List.of("chr1\t2001", "chr1\t2011", "chr1\t2021", "chr1\t2031",
                        "chr1\t2041", "chr1\t2051"), rows);
            }
            assertTrue(model + " loaded " + ArrowFileDataSource.batchesLoaded() + " of 20 batches",
                    ArrowFileDataSource.batchesLoaded() <= 4);
        }
    }

    @Test
    public void aRangeOnAnArrowFileEndsWithItsChromosomeUnderEveryModel() throws IOException {
        // Every batch crosses from one chromosome to the next, so the footer describes none of
        // them and all are candidates for a range. A JOIN reopens its right side at a chromosome
        // and reads it on, without a range filter after it, until a later chromosome: the read
        // has to end there, under the Arrow model too, rather than go on through every later
        // batch and skip the rows between them.
        Path crossing = root.resolve("crossing.arrow");
        org.gorpipe.gornew.api.Schema schema = org.gorpipe.gornew.api.Schema.of(List.of(
                new org.gorpipe.gornew.api.Field("Chrom", org.gorpipe.gornew.api.DataType.STRING),
                new org.gorpipe.gornew.api.Field("Pos", org.gorpipe.gornew.api.DataType.INT)));
        try (org.gorpipe.gornew.arrow.ArrowFileSink sink =
                     new org.gorpipe.gornew.arrow.ArrowFileSink(crossing, schema)) {
            for (int b = 1; b <= 6; b++) {
                String[] chroms = new String[100];
                int[] pos = new int[100];
                for (int r = 0; r < 100; r++) {
                    chroms[r] = "chr" + (r < 50 ? b : b + 1);
                    pos[r] = r < 50 ? 1000 + r : r;
                }
                sink.write(org.gorpipe.gornew.api.RecordBatch.of(schema,
                        List.of((org.gorpipe.gornew.api.ColumnVector)
                                        new org.gorpipe.gornew.api.StringColumn(chroms),
                                new org.gorpipe.gornew.api.IntColumn(pos)),
                        100));
            }
        }
        org.gorpipe.gornew.api.DataSource ranged =
                new ArrowFileDataSource(crossing).withRange("chr2", 0, Integer.MAX_VALUE);
        for (String model : RowModels.names()) {
            ArrowFileDataSource.resetBatchesLoaded();
            List<String> chroms = new ArrayList<>();
            try (CloseableBatchIterator it = ranged.partitions().get(0)
                    .scan(List.of(), RowModels.require(model))) {
                while (it.hasNext()) {
                    try (RecordBatch b = it.next()) {
                        for (int r = 0; r < b.rowCount(); r++) chroms.add(b.column(0).getString(r));
                    }
                }
            }
            assertTrue(model + " read on to " + chroms.get(chroms.size() - 1),
                    chroms.stream().allMatch(c -> c.compareTo("chr3") <= 0));
            assertTrue(model + " read chr2", chroms.contains("chr2"));
            assertTrue(model + " loaded " + ArrowFileDataSource.batchesLoaded() + " of 6 batches",
                    ArrowFileDataSource.batchesLoaded() <= 2);
        }
    }

    @Test
    public void aJoinReadsAnArrowRightSideChromosomeByChromosomeUnderEveryModel() throws IOException {
        // 1500 rows a chromosome, so the file's batches cross from one chromosome to the next.
        // A JOIN opens its right side again at each chromosome; under the Arrow model a batch is
        // handed out whole, the next chromosome's first rows with it, and those must not stand
        // in for the next chromosome's own reading.
        StringBuilder gor = new StringBuilder("##types:S,I,I,S\n#Chrom\tPos\tStop\tName\n");
        for (String chrom : List.of("chr1", "chr2", "chr3", "chr4")) {
            for (int i = 0; i < 1500; i++) {
                int pos = 1000 + i * 37;
                gor.append(chrom).append('\t').append(pos).append('\t').append(pos + 1 + i % 90)
                        .append("\tn").append(i % 5).append('\n');
            }
        }
        Files.writeString(root.resolve("segs.gor"), gor.toString());
        try (SimpleContext ctx = new SimpleContext(root, 1, "seeks")) {
            run(ctx, "gor segs.gor | write segs.arrow");
        }
        for (String query : List.of("gor segs.gor | join -snpseg %s", "gor segs.gor | join -ic -segseg %s")) {
            List<String> expected;
            try (SimpleContext ctx = new SimpleContext(root, 1, "seeks")) {
                expected = collect(ctx, String.format(query, "segs.gor"));
            }
            assertTrue(query, expected.size() > 1000);
            for (String model : RowModels.names()) {
                try (SimpleContext ctx = new SimpleContext(root, 1, "seeks")) {
                    ctx.setRowModel(RowModels.require(model));
                    assertEquals(query + " under " + model, expected,
                            collect(ctx, String.format(query, "segs.arrow")));
                }
            }
        }
    }

    /** The rows of a range, by filtering every row. */
    private static List<String> within(List<String> all, String range) {
        String chrom = range.substring(0, range.indexOf(':'));
        String[] bounds = range.substring(range.indexOf(':') + 1).split("-");
        int from = Integer.parseInt(bounds[0]);
        int to = Integer.parseInt(bounds[1]);
        List<String> out = new ArrayList<>();
        for (String row : all) {
            String[] cols = row.split("\t");
            int pos = Integer.parseInt(cols[1]);
            if (cols[0].equals(chrom) && pos >= from && pos <= to) out.add(row);
        }
        return out;
    }

    @Test
    public void anArrowFileWithoutRecordedBoundsStillReadsCorrectly() throws IOException {
        // A file from another tool carries no spans in its footer. Every batch is then read, as
        // before, and the answer is the same.
        Path plain = root.resolve("nobounds.arrow");
        org.gorpipe.gornew.api.Schema schema = org.gorpipe.gornew.api.Schema.of(List.of(
                new org.gorpipe.gornew.api.Field("Chrom", org.gorpipe.gornew.api.DataType.STRING),
                new org.gorpipe.gornew.api.Field("Pos", org.gorpipe.gornew.api.DataType.INT)));
        try (org.gorpipe.gornew.arrow.ArrowFileSink sink =
                     new org.gorpipe.gornew.arrow.ArrowFileSink(plain, schema)) {
            sink.write(org.gorpipe.gornew.api.RecordBatch.of(schema,
                    List.of((org.gorpipe.gornew.api.ColumnVector)
                                    new org.gorpipe.gornew.api.StringColumn(
                                            new String[]{"chr1", "chr1", "chr2"}),
                            new org.gorpipe.gornew.api.IntColumn(new int[]{100, 200, 100})),
                    3));
        }

        try (SimpleContext ctx = new SimpleContext(root, 1, "seeks")) {
            assertEquals(List.of("chr1\t100", "chr1\t200"),
                    collect(ctx, "gor -p chr1:1-1000 " + plain));
            assertEquals(List.of("chr2\t100"), collect(ctx, "gor -p chr2:1-1000 " + plain));
        }
    }

    // --- helpers ---

    private static String query(String range, String format) {
        return "gor -p " + range + " in." + format;
    }

    private List<String> seek(String range, String format, String model) {
        try (SimpleContext ctx = new SimpleContext(root, 1, "seeks")) {
            ctx.setRowModel(RowModels.require(model));
            return collect(ctx, query(range, format));
        }
    }

    /** The same rows, reached by reading everything and filtering — the answer to compare against. */
    private List<String> filteredScan(String range, String format, String model) {
        String chrom = range.substring(0, range.indexOf(':'));
        String[] bounds = range.substring(range.indexOf(':') + 1).split("-");
        int from = Integer.parseInt(bounds[0]);
        int to = Integer.parseInt(bounds[1]);
        try (SimpleContext ctx = new SimpleContext(root, 1, "seeks")) {
            ctx.setRowModel(RowModels.require(model));
            List<String> all = collect(ctx, "gor in." + format);
            List<String> out = new ArrayList<>();
            for (String row : all) {
                String[] cols = row.split("\t");
                int pos = Integer.parseInt(cols[1]);
                if (cols[0].equals(chrom) && pos >= from && pos <= to) out.add(row);
            }
            return out;
        }
    }

    private static void run(SimpleContext ctx, String query) {
        collect(ctx, query);
    }

    private static List<String> collect(SimpleContext ctx, String query) {
        var logical = new QueryParser(ctx).parse(query);
        PhysicalPlan physical = new QueryPlanner().plan(Optimizer.defaults().optimize(logical));
        List<String> out = new ArrayList<>();
        StringBuilder sb = new StringBuilder();
        try (CloseableBatchIterator it = physical.execute(ctx)) {
            while (it.hasNext()) {
                try (RecordBatch b = it.next()) {
                    for (int r = 0; r < b.rowCount(); r++) {
                        sb.setLength(0);
                        for (int c = 0; c < b.schema().size(); c++) {
                            if (c > 0) sb.append('\t');
                            b.column(c).appendTo(sb, r);
                        }
                        out.add(sb.toString());
                    }
                }
            }
        }
        return out;
    }
}
