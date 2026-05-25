package org.gorpipe.gornew;

import org.gorpipe.gor.auth.GorAuth;
import org.gorpipe.gor.auth.GorAuthInfo;
import org.gorpipe.gor.session.GorSession;
import org.gorpipe.gornew.adapters.OldSessionBridge;
import org.gorpipe.gornew.execution.SimpleContext;
import org.junit.After;
import org.junit.Test;

import java.nio.file.Paths;
import java.util.Optional;

import static org.junit.Assert.*;

public class AuthPassthroughTest {

    @After
    public void clearSession() {
        GorSession.currentSession.remove();
    }

    @Test
    public void simpleContextStoresAndReturnsAuth() {
        SimpleContext ctx = new SimpleContext(Paths.get("."), 1, "test");
        assertEquals(Optional.empty(), ctx.auth());

        StubAuth auth = new StubAuth();
        ctx.setAuth(auth);
        assertEquals(Optional.of(auth), ctx.auth());
        ctx.close();
    }

    @Test
    public void buildSessionReturnsNonNull() {
        OldSessionBridge bridge = OldSessionBridge.open(Paths.get("."));
        StubAuth auth = new StubAuth();
        GorSession session = bridge.buildSession("test-qid", auth);
        assertNotNull(session);
        assertEquals("test-qid", session.getRequestId());
    }

    @Test
    public void setAndClearCurrentSession() {
        OldSessionBridge bridge = OldSessionBridge.open(Paths.get("."));
        StubAuth auth = new StubAuth();
        GorSession session = bridge.buildSession("test-session", auth);
        assertNotNull(session);
        bridge.setCurrentSession(session);
        assertNotNull(GorSession.currentSession.get());
        bridge.clearCurrentSession();
        assertNull(GorSession.currentSession.get());
    }

    // Minimal GorAuth subclass for testing.
    private static final class StubAuth extends GorAuth {
        StubAuth() { super(null, null); }

        @Override
        public GorAuthInfo getGorAuthInfo(String sessionKey) {
            return null;
        }
    }
}
