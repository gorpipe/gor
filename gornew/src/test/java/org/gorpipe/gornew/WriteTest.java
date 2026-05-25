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

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

import htsjdk.samtools.util.BlockCompressedInputStream;

import static org.junit.Assert.assertEquals;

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
            assertEquals("#Chrom\tPos\tRef\tAlt", lines.get(0));
            assertEquals("##types:S,I,S,S", lines.get(1));
            assertEquals(7, lines.size()); // header + types pragma + 5 data rows
            assertEquals("chr1\t100\tA\tG", lines.get(2));
        } finally {
            Files.deleteIfExists(out);
        }
    }

    @Test
    public void writeGorzProducesBgzipCompressed() throws IOException {
        Path out = Files.createTempFile("gornew-write-", ".gorz");
        try {
            var ctx = ctxFor(TestSources.sampleGor(), out.getParent());
            run(ctx, "gor sample.gor | write " + out.toString());
            try (BlockCompressedInputStream in = new BlockCompressedInputStream(out.toFile());
                 BufferedReader r = new BufferedReader(new java.io.InputStreamReader(in, StandardCharsets.UTF_8))) {
                List<String> lines = new ArrayList<>();
                String line;
                while ((line = r.readLine()) != null) lines.add(line);
                assertEquals("#Chrom\tPos\tRef\tAlt", lines.get(0));
                assertEquals("##types:S,I,S,S", lines.get(1));
                assertEquals(7, lines.size()); // header + types pragma + 5 data rows
            }
        } finally {
            Files.deleteIfExists(out);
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
