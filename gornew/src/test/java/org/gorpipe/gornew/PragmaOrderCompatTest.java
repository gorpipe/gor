package org.gorpipe.gornew;

import org.gorpipe.gor.binsearch.GorSeekableIterator;
import org.gorpipe.gor.driver.adapters.StreamSourceSeekableFile;
import org.gorpipe.gor.driver.providers.stream.sources.file.FileSource;
import org.gorpipe.gor.model.Row;
import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.DataSource;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.ExecutionContext;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.optimizer.Optimizer;
import org.gorpipe.gornew.parser.QueryParser;
import org.gorpipe.gornew.physical.PhysicalPlan;
import org.gorpipe.gornew.planner.QueryPlanner;
import org.gorpipe.gornew.sources.NativeSchemaInference;
import org.gorpipe.gornew.support.TestSources;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.BufferedReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Where the {@code ##types:} pragma goes in a plain .gor file.
 *
 * Old gorpipe takes the first line beginning with '#' as the header and everything after it as
 * data, so a pragma written <em>below</em> the header is parsed as a row — and one whose chrom and
 * pos columns do not exist fails the query with "Column 1 does not exist". gornew wrote it there,
 * which made every .gor file it produced unreadable by the old engine. The pragma therefore goes
 * above the header, where the old engine skips it.
 *
 * Reading still accepts either order: files written by earlier gornew builds have it below.
 */
public class PragmaOrderCompatTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void oldEngineReadsPlainGorWrittenByGornew() throws Exception {
        Path out = write("sample.gor");

        List<String> rows = readWithOldEngine(out);

        assertEquals(5, rows.size());
        assertEquals("chr1\t100\tA\tG", rows.get(0));
        assertEquals("chr2\t150\tA\tG", rows.get(4));
    }

    @Test
    public void thePragmaPrecedesTheHeader() throws Exception {
        Path out = write("order.gor");

        List<String> lines = Files.readAllLines(out);
        // Above the header, so the old engine's "first # line is the header" rule skips it.
        assertEquals("##types:S,I,S,S", lines.get(0));
        assertEquals("#Chrom\tPos\tRef\tAlt", lines.get(1));
        assertEquals("chr1\t100\tA\tG", lines.get(2));
    }

    @Test
    public void gornewReadsBackTheTypesItWrote() throws Exception {
        Path out = write("roundtrip.gor");

        var result = schemaOf(out);
        assertEquals(2, result.headerLines());
        assertEquals(List.of("Chrom", "Pos", "Ref", "Alt"),
                result.schema().fields().stream().map(f -> f.name()).toList());
        assertEquals(List.of(DataType.STRING, DataType.INT, DataType.STRING, DataType.STRING),
                result.schema().fields().stream().map(f -> f.type()).toList());
        assertTrue(result.schema().genomicOrdered());
    }

    @Test
    public void aPragmaBelowTheHeaderIsStillRead() throws Exception {
        // The order earlier gornew builds wrote, which their files still carry.
        Path legacy = tmp.getRoot().toPath().resolve("legacy.gor");
        Files.writeString(legacy, "#Chrom\tPos\tScore\n##types:S,I,D\nchr1\t100\t3.5\n");

        var result = schemaOf(legacy);
        assertEquals(2, result.headerLines());
        assertEquals(DataType.DOUBLE, result.schema().field(2).type());
    }

    @Test
    public void aFileWithNoPragmaIsUnaffected() throws Exception {
        Path plain = tmp.getRoot().toPath().resolve("plain.gor");
        Files.writeString(plain, "#Chrom\tPos\tScore\nchr1\t100\t3.5\n");

        var result = schemaOf(plain);
        assertEquals(1, result.headerLines());
        // Pos is typed from its name; everything else stays text without a pragma.
        assertEquals(DataType.INT, result.schema().field(1).type());
        assertEquals(DataType.STRING, result.schema().field(2).type());
    }

    // --- helpers ---

    private Path write(String name) {
        Path root = tmp.getRoot().toPath();
        DataSource source = TestSources.sampleGor();
        ExecutionContext ctx = new ExecutionContext() {
            public Path projectRoot() { return root; }
            public int parallelism() { return 1; }
            public String queryId() { return "pragma-order"; }
            public DataSource open(String path) { return source; }
        };
        var logical = new QueryParser(ctx).parse("gor sample.gor | write " + name);
        PhysicalPlan physical = new QueryPlanner().plan(Optimizer.defaults().optimize(logical));
        try (CloseableBatchIterator it = physical.execute(ctx)) {
            while (it.hasNext()) {
                try (RecordBatch b = it.next()) {
                    // WRITE is terminal; draining is all that is needed.
                    b.rowCount();
                }
            }
        }
        return root.resolve(name);
    }

    private static NativeSchemaInference.SchemaResult schemaOf(Path path) throws Exception {
        try (BufferedReader r = Files.newBufferedReader(path)) {
            return NativeSchemaInference.readSchema(r);
        }
    }

    /** Reads the file with the old engine's own .gor reader and renders each row as TSV. */
    private static List<String> readWithOldEngine(Path path) {
        List<String> rows = new ArrayList<>();
        try (GorSeekableIterator it = new GorSeekableIterator(
                new StreamSourceSeekableFile(new FileSource(path.toString())))) {
            while (it.hasNext()) {
                Row r = it.next();
                rows.add(r.getAllCols().toString());
            }
        }
        return rows;
    }
}
