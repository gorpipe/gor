package org.gorpipe.gornew.oldgor;

import gorsat.process.GorSessionCacheManager;
import gorsat.process.PipeInstance;
import org.gorpipe.gor.session.GorContext;
import org.gorpipe.gor.session.GorSession;
import org.gorpipe.gornew.adapters.OldQueryDataSource;
import org.gorpipe.gornew.api.DataSource;
import org.gorpipe.gornew.api.ExecutionContext;
import org.gorpipe.gornew.logical.OldHeader;
import org.gorpipe.gornew.parser.OldCommandResolver;
import org.gorpipe.gornew.planner.OldEngine;
import org.gorpipe.gornew.planner.QueryPlanner;

import java.nio.file.Paths;
import java.util.List;

/**
 * Old gorpipe for gornew queries, registered under META-INF/services so that gornew finds it
 * whenever this module is on the classpath.
 */
public class BridgedOldEngine implements OldEngine {

    @Override
    public OldEngine.Session session(ExecutionContext ctx) {
        return new BridgedSession(ctx);
    }

    /**
     * One query's old session, rooted at the query's project root and carrying its security
     * context to the storage drivers. It is set up only when the query first uses an old command,
     * so a query of gornew's own commands pays nothing for it, and closing one that was never set
     * up does nothing.
     */
    public static final class BridgedSession implements OldEngine.Session {
        private final ExecutionContext ctx;
        private GorSession session;
        private boolean closed = false;

        private final OldCommandResolver headers = new OldCommandResolver() {
            @Override
            public OldHeader resolve(String command, List<String> inputHeader, boolean genomic, String args) {
                return new OldCommandHeaderResolver(gorContext()).resolve(command, inputHeader, genomic, args);
            }

            @Override
            public DataSource openSource(String source, boolean nor) {
                return new OldQueryDataSource(source,
                        () -> PipeInstance.createGorIterator(gorContext()).init(source), nor);
            }
        };

        public BridgedSession(ExecutionContext ctx) {
            this.ctx = ctx;
        }

        /** The old session, set up the first time it is asked for. */
        synchronized GorSession gorSession() {
            if (closed) throw new IllegalStateException("The old gorpipe session is closed");
            if (session == null) {
                String root = ctx.projectRoot() == null ? "" : ctx.projectRoot().toString();
                String cache = Paths.get(System.getProperty("java.io.tmpdir"), "gornew-cache").toString();
                String security = ctx.securityContext() == null ? "" : ctx.securityContext();
                session = CommandRegistryAdapter.newSession(root, cache, security);
            }
            return session;
        }

        private GorContext gorContext() {
            return gorSession().getGorContext();
        }

        @Override
        public OldCommandResolver resolver() {
            return headers;
        }

        @Override
        public QueryPlanner planner() {
            return new BridgedQueryPlanner(this::gorContext, ctx.fuseOld());
        }

        /** Whether an old session was set up and is still open. */
        synchronized boolean isOpen() {
            return session != null && !closed;
        }

        @Override
        public synchronized void close() {
            if (closed) return;
            closed = true;
            if (session != null) {
                try {
                    session.close();
                } finally {
                    // The session's cache is kept by request id until it is let go of here.
                    GorSessionCacheManager.invalidateCache(session.getRequestId());
                    // Setting up a session makes it the thread's current one; that ends with it.
                    if (GorSession.currentSession.get() == session) GorSession.currentSession.remove();
                }
            }
        }
    }
}
