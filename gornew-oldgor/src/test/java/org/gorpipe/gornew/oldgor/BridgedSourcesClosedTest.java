package org.gorpipe.gornew.oldgor;

import org.gorpipe.gornew.api.RowModels;
import org.gorpipe.gornew.execution.SimpleContext;
import org.gorpipe.gornew.execution.StdoutSink;
import org.gorpipe.gornew.script.ScriptExecutor;
import org.junit.Assert;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.AssumptionViolatedException;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * A command run on old gorpipe that opens a file of its own when it is set up — the right-hand
 * source of a MERGE or a JOIN — has that file closed when the query is done. The bridge sets such
 * a command up more than once (to learn its header, to learn whether it needs types); the setups it
 * does not run must close what they opened too, not leave it to the GC finalizer.
 */
public class BridgedSourcesClosedTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private Path root;
    private Path right;

    @BeforeClass
    public static void setUpEngine() {
        OldEngineTestSupport.ensureOldEngineReady();
    }

    @Before
    public void setUp() throws IOException {
        root = tmp.getRoot().toPath();
        Files.writeString(root.resolve("left.gor"), "Chrom\tPos\tRef\nchr1\t1\tA\nchr1\t5\tC\n");
        right = Files.writeString(root.resolve("right.gor"), "Chrom\tPos\tRef\nchr1\t1\tG\nchr2\t3\tT\n");
    }

    @Test
    public void mergeClosesItsRightSource() throws Exception {
        assertRightClosedAfter("gor left.gor | merge right.gor", true);
        assertRightClosedAfter("gor left.gor | merge right.gor", false);
    }

    @Test
    public void joinClosesItsRightSource() throws Exception {
        assertRightClosedAfter("gor left.gor | join -snpsnp right.gor", true);
        assertRightClosedAfter("gor left.gor | join -snpsnp right.gor", false);
    }

    @Test
    public void openFilesSeesAFileThisProcessHasOpen() throws Exception {
        // Guards the tests above against an lsof that lists nothing: they would then pass anyway.
        try (var in = Files.newInputStream(right)) {
            Assert.assertTrue(openFiles().contains(right.toRealPath().toString()));
        }
    }

    private void assertRightClosedAfter(String query, boolean fuse) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (SimpleContext ctx = new SimpleContext(root, 1, "closed")) {
            ctx.setRowModel(RowModels.require("heap"));
            ctx.setAsOld(Set.of("all"));
            ctx.setFuseOld(fuse);
            new ScriptExecutor(ctx).run(query, new StdoutSink(new PrintStream(bytes, true, StandardCharsets.UTF_8)));
        }
        Assert.assertFalse("no rows from " + query, bytes.toString(StandardCharsets.UTF_8).isBlank());
        String path = right.toRealPath().toString();
        Assert.assertFalse("right source still open after " + query + " (fuse " + fuse + ")",
                openFiles().contains(path));
    }

    /** The files this JVM has open, by asking lsof about this process only. */
    private List<String> openFiles() throws Exception {
        Path out = tmp.newFile().toPath();
        Process lsof;
        try {
            lsof = new ProcessBuilder("lsof", "-w", "-Fn", "-p", String.valueOf(ProcessHandle.current().pid()))
                    .redirectErrorStream(true).redirectOutput(out.toFile()).start();
        } catch (IOException e) {
            throw new AssumptionViolatedException("lsof is not available", e);
        }
        Assert.assertTrue("lsof timed out", lsof.waitFor(60, TimeUnit.SECONDS));
        Assert.assertEquals("lsof failed: " + Files.readString(out), 0, lsof.exitValue());
        return Files.readAllLines(out).stream()
                .filter(line -> line.startsWith("n"))
                .map(line -> line.substring(1))
                .toList();
    }
}
