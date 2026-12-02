package org.gorpipe.gornew.adapters.scalabridge;

import org.gorpipe.gor.model.DriverBackedFileReader;
import org.gorpipe.gor.session.GorSession;
import org.gorpipe.gornew.execution.SimpleContext;
import org.gorpipe.gornew.execution.StdoutSink;
import org.gorpipe.gornew.planner.OldEngine;
import org.gorpipe.gornew.script.ScriptExecutor;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * The old gorpipe session a query uses: set up with the query's credentials, and let go of when
 * the query is done.
 */
public class OldSessionTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void theOldSessionCarriesTheQuerysSecurityContext() throws Exception {
        Path root = tmp.getRoot().toPath();
        try (SimpleContext ctx = new SimpleContext(root, 1, "old-session")) {
            ctx.setSecurityContext("test-security-context");
            try (OldEngine.Session s = OldEngine.sessionFor(ctx)) {
                BridgedOldEngine.BridgedSession bridged = (BridgedOldEngine.BridgedSession) s;
                GorSession session = bridged.gorSession();
                DriverBackedFileReader reader =
                        (DriverBackedFileReader) session.getProjectContext().getFileReader();
                assertEquals("test-security-context", reader.getSecurityContext());
                assertEquals(root.toString(), session.getProjectContext().getRoot());
            }
        }
    }

    @Test
    public void aSessionIsSetUpOnlyWhenUsedAndClosedOnce() throws Exception {
        Path root = tmp.getRoot().toPath();
        try (SimpleContext ctx = new SimpleContext(root, 1, "old-session")) {
            BridgedOldEngine.BridgedSession unused = (BridgedOldEngine.BridgedSession) OldEngine.sessionFor(ctx);
            assertFalse(unused.isOpen());
            unused.close();
            unused.close();

            BridgedOldEngine.BridgedSession used = (BridgedOldEngine.BridgedSession) OldEngine.sessionFor(ctx);
            used.resolver().resolve("rename", List.of("Chrom", "Pos", "A"), true, "A B");
            assertTrue(used.isOpen());
            GorSession session = used.gorSession();
            used.close();
            assertFalse(used.isOpen());
            assertNotSame(session, GorSession.currentSession.get());
            assertThrows(IllegalStateException.class, used::gorSession);
        }
    }

    @Test
    public void aScriptWithOldCommandsRunsUnderItsOwnSessionEachTime() throws Exception {
        Path root = tmp.getRoot().toPath();
        Files.writeString(root.resolve("in.gor"), "#Chrom\tPos\tA\nchr1\t1\tx\nchr1\t2\ty\n");
        try (SimpleContext ctx = new SimpleContext(root, 1, "old-session")) {
            ScriptExecutor executor = new ScriptExecutor(ctx);
            String first = run(executor, "gor in.gor | hide A | rename Pos P");
            String second = run(executor, "gor in.gor | hide A | rename Pos P");
            assertEquals("Chrom\tP\nchr1\t1\nchr1\t2\n", first.replace("#", ""));
            assertEquals(first, second);
        }
    }

    private static String run(ScriptExecutor executor, String query) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        executor.run(query, new StdoutSink(new PrintStream(bytes, true, StandardCharsets.UTF_8)));
        return bytes.toString(StandardCharsets.UTF_8);
    }
}
