package org.gorpipe.gornew;

import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.DataSource;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.ExecutionContext;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.RowModel;
import org.gorpipe.gornew.api.RowModels;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.arrow.ArrowFileDataSource;
import org.gorpipe.gornew.arrow.ArrowRowModel;
import org.gorpipe.gornew.execution.SimpleContext;
import org.gorpipe.gornew.optimizer.Optimizer;
import org.gorpipe.gornew.parser.QueryParser;
import org.gorpipe.gornew.physical.PhysicalPlan;
import org.gorpipe.gornew.planner.QueryPlanner;
import org.gorpipe.gornew.support.TestSources;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * The Arrow IPC file format, read and written natively.
 *
 * Unlike .gor and .gorz, this format carries types, so the round trip is the interesting property:
 * what comes back has the schema the query produced rather than one re-inferred from text. The
 * other property worth pinning is that reading under the Arrow row model transfers the file's
 * buffers instead of copying them — which only stays true if the transferred batches are still
 * released, so the allocator is checked for a clean zero at the end.
 */
public class ArrowFileFormatTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void roundTripsRowsAndTypesThroughTheQueryEngine() throws Exception {
        Path root = tmp.getRoot().toPath();
        Files.writeString(root.resolve("in.gor"),
                "#Chrom\tPos\tRef\tCount\tFreq\tHit\n"
                        + "##types:S,I,S,L,D,B\n"
                        + "chr1\t100\tA\t7\t0.5\ttrue\n"
                        + "chr1\t200\tC\t8\t0.25\tfalse\n"
                        + "chr2\t50\tG\t9\t0.125\ttrue\n");

        runNative(root, "gor in.gor | write out.arrow");

        Path out = root.resolve("out.arrow");
        assertTrue(Files.exists(out));
        assertTrue(ArrowFileDataSource.isArrowFile(out));

        // Types survived: a .gor round trip would have re-inferred them from text, a .gorz one
        // would have lost them entirely.
        Schema schema = new ArrowFileDataSource(out).schema();
        assertEquals(List.of(DataType.STRING, DataType.INT, DataType.STRING,
                        DataType.LONG, DataType.DOUBLE, DataType.BOOLEAN),
                schema.fields().stream().map(f -> f.type()).toList());
        assertTrue("Chrom/Pos leading columns mark the file as genomically ordered",
                schema.genomicOrdered());

        assertEquals(List.of("chr1\t100\tA\t7\t0.5\ttrue",
                        "chr1\t200\tC\t8\t0.25\tfalse",
                        "chr2\t50\tG\t9\t0.125\ttrue"),
                runNativeCollecting(root, "gor out.arrow"));
    }

    @Test
    public void bothRowModelsReadTheSameRows() throws Exception {
        Path arrow = writeSample();
        assertEquals(read(arrow, RowModels.require("heap")),
                read(arrow, RowModels.require("arrow")));
    }

    @Test
    public void readingUnderTheArrowModelTransfersBuffersAndReleasesThemAll() throws Exception {
        Path arrow = writeSample();
        ArrowRowModel model = new ArrowRowModel();
        List<String> rows;
        try {
            rows = read(arrow, model);
            assertEquals(0L, model.allocatedBytes());
            // Buffers were handed over, not built from scratch, so something was allocated.
            assertTrue("expected the transferred file buffers to show in the allocator's peak",
                    model.peakAllocatedBytes() > 0);
        } finally {
            // Fails if any batch was left open.
            model.close();
        }
        assertEquals(5, rows.size());
    }

    @Test
    public void projectionReadsOnlyTheColumnsAsked() throws Exception {
        Path arrow = writeSample();
        DataSource src = new ArrowFileDataSource(arrow);
        ArrowRowModel model = new ArrowRowModel();
        try (CloseableBatchIterator it = src.partitions().get(0)
                .scan(List.of("Chrom", "Alt"), model)) {
            List<String> out = new ArrayList<>();
            while (it.hasNext()) {
                try (RecordBatch b = it.next()) {
                    assertEquals(2, b.schema().size());
                    assertEquals("Alt", b.schema().field(1).name());
                    out.addAll(render(b));
                }
            }
            assertEquals(List.of("chr1\tG", "chr1\tT", "chr1\tA", "chr2\tC", "chr2\tG"), out);
        } finally {
            model.close();
        }
    }

    @Test
    public void nullsSurviveTheRoundTrip() throws Exception {
        Path root = tmp.getRoot().toPath();
        // An empty field is a null in both directions.
        Files.writeString(root.resolve("nulls.gor"),
                "#Chrom\tPos\tRef\tCount\n"
                        + "##types:S,I,S,I\n"
                        + "chr1\t100\t\t7\n"
                        + "chr1\t200\tC\t\n");

        runNative(root, "gor nulls.gor | write nulls.arrow");

        assertEquals(List.of("chr1\t100\t\t7", "chr1\t200\tC\t"),
                runNativeCollecting(root, "gor nulls.arrow"));
    }

    @Test
    public void nonAsciiTextSurvivesTheRoundTrip() throws Exception {
        Path root = tmp.getRoot().toPath();
        // The write path encodes ASCII byte for byte and only falls back for anything else, so
        // the fallback needs its own case.
        Files.writeString(root.resolve("utf.gor"),
                "#Chrom\tPos\tNote\n"
                        + "##types:S,I,S\n"
                        + "chr1\t100\tnaïve\n"
                        + "chr1\t200\tplain\n");

        runNative(root, "gor utf.gor | write utf.arrow");

        assertEquals(List.of("chr1\t100\tnaïve", "chr1\t200\tplain"),
                runNativeCollecting(root, "gor utf.arrow"));
    }

    @Test
    public void stoppingEarlyReleasesTheReadersBuffers() throws Exception {
        Path root = tmp.getRoot().toPath();
        Files.writeString(root.resolve("many.gor"), manyRows(5000));

        try (SimpleContext ctx = new SimpleContext(root, 1, "arrow-early")) {
            collect(ctx, "gor many.gor | write many.arrow");
        }

        // A query that stops after a few rows leaves the file reader part way through, and the
        // reader owns Arrow buffers of its own. Its allocator fails the close if any are still
        // outstanding, so this throws rather than passing quietly when they are not released.
        for (String model : List.of("heap", "arrow")) {
            try (SimpleContext ctx = new SimpleContext(root, 1, "arrow-early")) {
                ctx.setRowModel(RowModels.require(model));
                assertEquals("model " + model, 5,
                        collect(ctx, "gor " + root.resolve("many.arrow") + " | top 5").size());
            }
        }
    }

    @Test
    public void aTextFileIsNotMistakenForAnArrowFile() throws Exception {
        Path text = tmp.newFile("plain.gor").toPath();
        Files.writeString(text, "#Chrom\tPos\nchr1\t1\n");
        assertFalse(ArrowFileDataSource.isArrowFile(text));
    }

    // --- helpers ---

    /** Enough rows to span several batches, so stopping early really does stop part way. */
    private static String manyRows(int rows) {
        StringBuilder sb = new StringBuilder("##types:S,I,S,I\n#Chrom\tPos\tRef\tCount\n");
        String[] bases = {"A", "C", "G", "T"};
        for (int i = 0; i < rows; i++) {
            sb.append("chr1\t").append((i + 1) * 10).append('\t')
                    .append(bases[i % 4]).append('\t').append(i).append('\n');
        }
        return sb.toString();
    }

    /** Writes the shared sample as an Arrow file, through the write path under test. */
    private Path writeSample() {
        Path root = tmp.getRoot().toPath();
        DataSource source = TestSources.sampleGor();
        ExecutionContext ctx = new ExecutionContext() {
            public Path projectRoot() { return root; }
            public int parallelism() { return 1; }
            public String queryId() { return "arrow-write"; }
            public DataSource open(String path) { return source; }
        };
        run(ctx, "gor sample.gor | write sample.arrow");
        return root.resolve("sample.arrow");
    }

    /** Runs a query against the real source routing, which is what resolves .arrow paths. */
    private static void runNative(Path root, String query) {
        try (SimpleContext ctx = new SimpleContext(root, 1, "arrow-native")) {
            run(ctx, query);
        }
    }

    private static List<String> runNativeCollecting(Path root, String query) {
        try (SimpleContext ctx = new SimpleContext(root, 1, "arrow-native")) {
            return collect(ctx, query);
        }
    }

    private static void run(ExecutionContext ctx, String query) {
        collect(ctx, query);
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

    /** Reads an Arrow file directly under a given model, bypassing the query engine. */
    private static List<String> read(Path arrow, RowModel model) {
        DataSource src = new ArrowFileDataSource(arrow);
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
