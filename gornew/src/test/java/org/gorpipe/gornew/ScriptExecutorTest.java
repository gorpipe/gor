package org.gorpipe.gornew;

import org.gorpipe.gornew.api.DataSource;
import org.gorpipe.gornew.api.ExecutionContext;
import org.gorpipe.gornew.execution.SimpleContext;
import org.gorpipe.gornew.execution.StdoutSink;
import org.gorpipe.gornew.script.ScriptExecutor;
import org.gorpipe.gornew.support.TestSources;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class ScriptExecutorTest {

    private ExecutionContext ctx(DataSource source) {
        return new ExecutionContext() {
            public Path projectRoot() { return Paths.get("."); }
            public int parallelism() { return 1; }
            public String queryId() { return "t"; }
            public DataSource open(String path) { return source; }
        };
    }

    @Test
    public void runsCreateThenMain() {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        PrintStream ps = new PrintStream(buf);
        new ScriptExecutor(ctx(TestSources.sampleGor()))
                .run("create foo = gor sample.gor | top 2; gor [foo]", new StdoutSink(ps));
        String out = buf.toString(StandardCharsets.UTF_8);
        assertTrue("expected header, got: " + out, out.contains("Chrom"));
        assertTrue("expected chr1 100 row: " + out, out.contains("chr1\t100\tA\tG"));
        assertTrue("expected chr1 200 row: " + out, out.contains("chr1\t200\tC\tT"));
        // Should not contain chr2 50 (because top 2 cut it off).
        assertTrue("should not contain chr2 50: " + out, !out.contains("chr2\t50"));
    }

    @Test
    public void runsInlineSubquery() {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        PrintStream ps = new PrintStream(buf);
        new ScriptExecutor(ctx(TestSources.sampleGor()))
                .run("gor <(gor sample.gor | top 3)> | top 1", new StdoutSink(ps));
        String out = buf.toString(StandardCharsets.UTF_8);
        assertTrue(out.contains("chr1\t100\tA\tG"));
        // Exactly one data row + header
        assertTrue("expected exactly 1 data row, got: " + out,
                out.trim().split("\n").length == 2);
    }

    @Test
    public void runsSingleStatementWithoutCreate() {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        PrintStream ps = new PrintStream(buf);
        new ScriptExecutor(ctx(TestSources.sampleGor()))
                .run("gor sample.gor | top 1", new StdoutSink(ps));
        String out = buf.toString(StandardCharsets.UTF_8);
        assertTrue(out.contains("chr1\t100\tA\tG"));
    }

    @Test
    public void varSubstitution() throws Exception {
        Path tmp = Files.createTempFile("gortest", ".gor");
        Files.writeString(tmp, "#Chrom\tPos\tVal\nchr1\t100\tHello\n");
        tmp.toFile().deleteOnExit();

        SimpleContext ctx = new SimpleContext(Paths.get(".").toAbsolutePath().normalize(), 1, "vartest");
        ctx.setVariable("myfile", tmp.toString());

        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        PrintStream ps = new PrintStream(buf);
        try (ctx) {
            new ScriptExecutor(ctx).run("gor #myfile# | top 1", new StdoutSink(ps));
        }
        String out = buf.toString(StandardCharsets.UTF_8);
        assertTrue("expected Hello in output, got: " + out, out.contains("Hello"));
    }
}
