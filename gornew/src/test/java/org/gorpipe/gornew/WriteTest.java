package org.gorpipe.gornew;

import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.DataSource;
import org.gorpipe.gornew.api.ExecutionContext;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.optimizer.Optimizer;
import org.gorpipe.gornew.parser.QueryParser;
import org.gorpipe.gornew.physical.PhysicalPlan;
import org.gorpipe.gornew.planner.QueryPlanner;
import org.gorpipe.gornew.support.TestSources;
import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

public class WriteTest {

    private ExecutionContext ctxFor(DataSource source, Path root) {
        return new ExecutionContext() {
            public Path projectRoot() { return root; }
            public int parallelism() { return 1; }
            public String queryId() { return "w"; }
            public DataSource open(String path) { return source; }
        };
    }

    @Test
    public void writeTsvCreatesFileAndIsTerminal() throws IOException {
        Path out = Files.createTempFile("gornew-write-", ".gor");
        try {
            var ctx = ctxFor(TestSources.sampleGor(), out.getParent());
            List<String> rows = run(ctx, "gor sample.gor | write " + out.toString());
            // Write is terminal — no rows emitted downstream.
            assertEquals(0, rows.size());

            List<String> lines = Files.readAllLines(out, StandardCharsets.UTF_8);
            assertEquals("##types:S,I,S,S", lines.get(0));
            assertEquals("#Chrom\tPos\tRef\tAlt", lines.get(1));
            assertEquals(7, lines.size()); // types pragma + header + 5 data rows
            assertEquals("chr1\t100\tA\tG", lines.get(2));
        } finally {
            Files.deleteIfExists(out);
        }
    }

    /**
     * .gorz is written in old-gorpipe GORZ framing so the two engines can exchange compressed
     * files; it is deliberately no longer BGZF. Read-back compatibility lives in
     * {@link GorzWriteCompatTest}.
     */
    @Test
    public void writeGorzIsNotBgzip() throws IOException {
        Path out = Files.createTempFile("gornew-write-", ".gorz");
        try {
            var ctx = ctxFor(TestSources.sampleGor(), out.getParent());
            run(ctx, "gor sample.gor | write " + out.toString());

            byte[] head = new byte[4];
            try (var in = Files.newInputStream(out)) {
                assertEquals(4, in.read(head));
            }
            boolean bgzf = (head[0] & 0xff) == 0x1f && (head[1] & 0xff) == 0x8b
                    && (head[2] & 0xff) == 0x08 && (head[3] & 0xff) == 0x04;
            assertFalse("expected GORZ framing, not BGZF", bgzf);
        } finally {
            Files.deleteIfExists(out);
        }
    }

    /**
     * A WRITE with options is old gorpipe's, which is not here, so it is refused: read
     * natively, the options were taken for part of the file's name, and "-c out.gor" was written.
     */
    @Test
    public void writeWithOptionsIsLeftToOldGorpipe() throws IOException {
        Path dir = Files.createTempDirectory("gornew-write-");
        try {
            var ctx = ctxFor(TestSources.sampleGor(), dir);
            for (String q : List.of("gor sample.gor | write -c out.gor", "gor sample.gor | write -link l.gor out.gorz",
                    "gor sample.gor | write out.gor -r", "gor sample.gor | write a.gor b.gor")) {
                try {
                    run(ctx, q);
                    org.junit.Assert.fail(q + " ran natively");
                } catch (IllegalArgumentException expected) {
                    org.junit.Assert.assertTrue(q + ": " + expected.getMessage(),
                            expected.getMessage().contains("implemented natively"));
                }
            }
            try (var files = Files.list(dir)) {
                assertEquals(List.of(), files.toList());
            }
        } finally {
            try (var files = Files.list(dir)) {
                for (Path f : files.toList()) Files.deleteIfExists(f);
            }
            Files.deleteIfExists(dir);
        }
    }

    private static List<String> run(ExecutionContext ctx, String query) {
        var logical = new QueryParser(ctx).parse(query);
        var optimized = Optimizer.defaults().optimize(logical);
        PhysicalPlan physical = new QueryPlanner().plan(optimized);
        List<String> out = new ArrayList<>();
        try (CloseableBatchIterator it = physical.execute(ctx)) {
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
