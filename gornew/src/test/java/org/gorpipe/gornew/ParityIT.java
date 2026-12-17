package org.gorpipe.gornew;

import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.execution.SimpleContext;
import org.gorpipe.gornew.execution.StdoutSink;
import org.gorpipe.gornew.optimizer.Optimizer;
import org.gorpipe.gornew.parser.QueryParser;
import org.gorpipe.gornew.physical.PhysicalPlan;
import org.gorpipe.gornew.planner.QueryPlanner;
import org.gorpipe.test.IntegrationTests;
import org.junit.Test;
import org.junit.experimental.categories.Category;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertTrue;

/**
 * Smoke test that the gornew CLI stack produces well-formed TSV output for a tiny file.
 * The byte-for-byte parity comparison against old gorpipe is performed by the
 * /gor-parity Claude Code skill at development time; this test just guards the
 * gornew end-to-end path.
 */
@Category(IntegrationTests.class)
public class ParityIT {

    @Test
    public void gornewProducesExpectedOutput() throws IOException {
        Path tmp = Files.createTempFile("gornew-parity", ".gor");
        try {
            Files.writeString(tmp, "Chrom\tPos\tRef\tAlt\nchr1\t100\tA\tG\nchr1\t200\tC\tT\nchr2\t50\tT\tC\n");
            String output = captureRun(tmp, "gor " + tmp + " | top 2");
            String[] lines = output.split("\n");
            assertTrue("Expected at least 3 lines (header + 2 data), got: " + output, lines.length >= 3);
            assertTrue(lines[0].startsWith("Chrom"));
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private String captureRun(Path projectRoot, String query) {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        PrintStream ps = new PrintStream(buf);
        try (SimpleContext ctx = new SimpleContext(projectRoot.getParent(), 1, "parity")) {
            var logical = new QueryParser(ctx).parse(query);
            var optimized = Optimizer.defaults().optimize(logical);
            PhysicalPlan physical = new QueryPlanner().plan(optimized);
            try (CloseableBatchIterator it = physical.execute(ctx)) {
                new StdoutSink(ps).drain(physical.schema(), it);
            }
        }
        ps.flush();
        return buf.toString();
    }
}
