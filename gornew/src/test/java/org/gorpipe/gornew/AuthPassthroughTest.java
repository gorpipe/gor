package org.gorpipe.gornew;

import org.gorpipe.gor.session.GorSession;
import org.gorpipe.gornew.adapters.OldSessionBridge;
import org.gorpipe.gornew.execution.SimpleContext;
import org.junit.After;
import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

/**
 * Credentials reach the storage drivers as a security-context string carried on the session's
 * FileReader — that is what DriverBackedFileReader puts on every SourceReference it builds.
 * The session the bridge built used to be created with no ProjectContext at all and the auth
 * argument was dropped on the floor, so an adapter-routed source was opened with no credentials
 * and anything reading currentSession.getProjectContext() got null.
 */
public class AuthPassthroughTest {

    private static final String SECURITY_CONTEXT = "-Z dGVzdC10b2tlbg==";

    @After
    public void clearSession() {
        GorSession.currentSession.remove();
    }

    @Test
    public void simpleContextStoresAndReturnsSecurityContext() {
        try (SimpleContext ctx = new SimpleContext(Paths.get("."), 1, "test")) {
            assertEquals("", ctx.securityContext());
            ctx.setSecurityContext(SECURITY_CONTEXT);
            assertEquals(SECURITY_CONTEXT, ctx.securityContext());
        }
    }

    @Test
    public void buildSessionInitialisesProjectContext() {
        Path root = Paths.get(".").toAbsolutePath().normalize();
        OldSessionBridge bridge = OldSessionBridge.open(root);
        GorSession session = bridge.buildSession("test-qid", SECURITY_CONTEXT);

        assertNotNull(session);
        assertEquals("test-qid", session.getRequestId());
        assertNotNull("session must be initialised, not a bare GorSession", session.getProjectContext());
        assertNotNull(session.getSystemContext());
        assertEquals(root.toString(), session.getProjectContext().getRoot());
    }

    @Test
    public void buildSessionCarriesTheSecurityContextOnTheFileReader() {
        OldSessionBridge bridge = OldSessionBridge.open(Paths.get(".").toAbsolutePath().normalize());
        GorSession session = bridge.buildSession("test-qid", SECURITY_CONTEXT);

        assertEquals("the security context is what actually reaches the drivers",
                SECURITY_CONTEXT, session.getProjectContext().getFileReader().getSecurityContext());
    }

    @Test
    public void setAndClearCurrentSession() {
        OldSessionBridge bridge = OldSessionBridge.open(Paths.get("."));
        GorSession session = bridge.buildSession("test-session", SECURITY_CONTEXT);
        bridge.setCurrentSession(session);
        assertSame(session, GorSession.currentSession.get());
        bridge.clearCurrentSession();
        assertNull(GorSession.currentSession.get());
    }

    /** The session must actually be installed while the source is opened, and restored after. */
    @Test
    public void openWithSecurityContextInstallsAndRestoresTheSession() throws Exception {
        Path dir = Files.createTempDirectory("auth-open-");
        Path file = dir.resolve("x.gor");
        Files.writeString(file, "#Chrom\tPos\tVal\nchr1\t100\tA\n");
        GorSession outer = new GorSession("outer");
        try {
            OldSessionBridge bridge = OldSessionBridge.open(dir);
            bridge.setCurrentSession(outer);

            // A native local .gor bypasses the session entirely, but the outer session must
            // still be the one left installed afterwards.
            assertNotNull(bridge.openDataSourceWithSecurityContext(file.toString(), SECURITY_CONTEXT));
            assertSame(outer, GorSession.currentSession.get());
        } finally {
            Files.deleteIfExists(file);
            Files.deleteIfExists(dir);
        }
    }
}
