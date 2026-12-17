package org.gorpipe.gornew.planner;

import org.gorpipe.gornew.api.ExecutionContext;
import org.gorpipe.gornew.parser.OldCommandResolver;
import org.gorpipe.gornew.parser.QueryParser;

import java.util.Iterator;
import java.util.ServiceLoader;

/**
 * Old gorpipe, for the commands gornew does not implement itself.
 *
 * gornew cannot see old gorpipe; the module that bridges the two registers an implementation
 * under {@code META-INF/services}. When one is on the classpath every query can use old gorpipe's
 * commands; when none is, a query with such a command fails to plan, as it always did.
 */
public interface OldEngine {

    /**
     * What one query needs of old gorpipe, sharing one old session between them.
     *
     * Whoever asks for a session closes it, once the query's results have been read: old commands
     * are set up again when a plan is executed, so the session has to outlive the iterator.
     */
    interface Session extends AutoCloseable {

        /** Asks old gorpipe for an old command's header while the query is parsed. */
        OldCommandResolver resolver();

        /** Plans the query, running old commands on old gorpipe. */
        QueryPlanner planner();

        /** Releases the old session, if the query ever set one up. */
        @Override
        void close();
    }

    /**
     * A session for one query. Old gorpipe is set up only once the query uses it, rooted at the
     * query's project root and carrying its security context to the storage drivers.
     */
    Session session(ExecutionContext ctx);

    /** The registered old engine, or null when old gorpipe is not on the classpath. */
    static OldEngine find() {
        return Holder.ENGINE;
    }

    /** A session for {@code ctx}, or null when old gorpipe is not on the classpath. */
    static Session sessionFor(ExecutionContext ctx) {
        OldEngine engine = find();
        return engine == null ? null : engine.session(ctx);
    }

    /** A parser that asks {@code session} about old commands, or a plain one without it. */
    static QueryParser parser(ExecutionContext ctx, Session session) {
        return new QueryParser(ctx, session == null ? null : session.resolver());
    }

    /** The planner of {@code session}, or gornew's own without it. */
    static QueryPlanner planner(Session session) {
        return session == null ? new QueryPlanner() : session.planner();
    }

    final class Holder {
        private Holder() {}

        static final OldEngine ENGINE = load();

        private static OldEngine load() {
            Iterator<OldEngine> it = ServiceLoader.load(OldEngine.class).iterator();
            return it.hasNext() ? it.next() : null;
        }
    }
}
