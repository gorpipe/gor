package org.gorpipe.gornew;

import org.gorpipe.gor.binsearch.GorzSeekableIterator;
import org.gorpipe.gor.driver.adapters.StreamSourceSeekableFile;
import org.gorpipe.gor.driver.providers.stream.sources.file.FileSource;
import org.gorpipe.gor.model.Row;
import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.DataSource;
import org.gorpipe.gornew.api.ExecutionContext;
import org.gorpipe.gornew.optimizer.Optimizer;
import org.gorpipe.gornew.parser.QueryParser;
import org.gorpipe.gornew.physical.PhysicalPlan;
import org.gorpipe.gornew.planner.QueryPlanner;
import org.gorpipe.gornew.support.TestSources;
import org.junit.After;
import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * A .gorz written by gornew has to be readable by old gorpipe. gornew used to write BGZF via
 * HTSJDK, which old gorpipe does not recognise at all — the two engines could not exchange
 * compressed files. The write path now produces real GORZ framing, so these tests read gornew's
 * output back with the old engine's own reader, GorzSeekableIterator.
 */
public class GorzWriteCompatTest {

    private Path out;

    @After
    public void tearDown() throws Exception {
        if (out != null) {
            Files.deleteIfExists(out);
            Files.deleteIfExists(out.resolveSibling(out.getFileName() + ".gori"));
        }
    }

    @Test
    public void oldEngineReadsGorzWrittenByGornew() throws Exception {
        out = Files.createTempFile("gornew-gorz-", ".gorz");
        Files.deleteIfExists(out); // the writer creates it

        runQuery("gor sample.gor | write " + out);

        List<String> rows = readWithOldEngine(out);
        assertEquals(5, rows.size());
        assertEquals("chr1\t100\tA\tG", rows.get(0));
        assertEquals("chr1\t200\tC\tT", rows.get(1));
        assertEquals("chr1\t300\tG\tA", rows.get(2));
        assertEquals("chr2\t50\tT\tC", rows.get(3));
        assertEquals("chr2\t150\tA\tG", rows.get(4));
    }

    @Test
    public void headerIsAPlainGorzHeaderWithoutHashOrTypesPragma() throws Exception {
        out = Files.createTempFile("gornew-gorz-hdr-", ".gorz");
        Files.deleteIfExists(out);

        runQuery("gor sample.gor | write " + out);

        try (GorzSeekableIterator it = openOld(out)) {
            // GORZ carries a single tab-separated header line with no leading '#'. A ##types
            // pragma cannot go here: it would be framed as a data block and its missing chrom/pos
            // key would corrupt the file.
            assertEquals("Chrom\tPos\tRef\tAlt", it.getHeader());
        }
    }

    @Test
    public void writtenFileIsNotBgzf() throws Exception {
        out = Files.createTempFile("gornew-gorz-magic-", ".gorz");
        Files.deleteIfExists(out);

        runQuery("gor sample.gor | write " + out);

        byte[] head = new byte[4];
        try (var in = Files.newInputStream(out)) {
            assertEquals(4, in.read(head));
        }
        boolean bgzf = (head[0] & 0xff) == 0x1f && (head[1] & 0xff) == 0x8b
                && (head[2] & 0xff) == 0x08 && (head[3] & 0xff) == 0x04;
        assertTrue("expected GORZ framing, got BGZF magic", !bgzf);
    }

    @Test
    public void plainGorOutputStillCarriesTheTypesPragma() throws Exception {
        out = Files.createTempFile("gornew-plain-", ".gor");

        runQuery("gor sample.gor | write " + out);

        List<String> lines = Files.readAllLines(out);
        // Pragma above the header, so old gorpipe skips it instead of reading it as a row.
        assertEquals("##types:S,I,S,S", lines.get(0));
        assertEquals("#Chrom\tPos\tRef\tAlt", lines.get(1));
    }

    // --- helpers ---

    private void runQuery(String query) {
        DataSource source = TestSources.sampleGor();
        ExecutionContext ctx = new ExecutionContext() {
            public Path projectRoot() { return out.getParent(); }
            public int parallelism() { return 1; }
            public String queryId() { return "gorz-compat"; }
            public DataSource open(String path) { return source; }
        };
        var logical = new QueryParser(ctx).parse(query);
        PhysicalPlan physical = new QueryPlanner().plan(Optimizer.defaults().optimize(logical));
        try (CloseableBatchIterator it = physical.execute(ctx)) {
            while (it.hasNext()) it.next();
        }
    }

    private static GorzSeekableIterator openOld(Path path) {
        return new GorzSeekableIterator(new StreamSourceSeekableFile(new FileSource(path.toString())));
    }

    /** Reads the file with the old engine's GORZ reader and renders each row as TSV. */
    private static List<String> readWithOldEngine(Path path) {
        List<String> rows = new ArrayList<>();
        try (GorzSeekableIterator it = openOld(path)) {
            while (it.hasNext()) {
                Row r = it.next();
                rows.add(r.getAllCols().toString());
            }
        }
        return rows;
    }
}
