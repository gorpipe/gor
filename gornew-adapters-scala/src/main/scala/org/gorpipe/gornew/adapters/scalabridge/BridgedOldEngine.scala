package org.gorpipe.gornew.adapters.scalabridge

import gorsat.process.GorSessionCacheManager
import org.gorpipe.gor.session.{GorContext, GorSession}
import org.gorpipe.gornew.api.ExecutionContext
import org.gorpipe.gornew.parser.OldCommandResolver
import org.gorpipe.gornew.planner.{OldEngine, QueryPlanner}

/**
 * Old gorpipe for gornew queries, registered under META-INF/services so that gornew finds it
 * whenever this module is on the classpath.
 */
class BridgedOldEngine extends OldEngine {
  override def session(ctx: ExecutionContext): OldEngine.Session = new BridgedOldEngine.BridgedSession(ctx)
}

object BridgedOldEngine {

  /**
   * One query's old session, rooted at the query's project root and carrying its security context
   * to the storage drivers. It is set up only when the query first uses an old command, so a
   * query of gornew's own commands pays nothing for it, and closing one that was never set up
   * does nothing.
   */
  final class BridgedSession(ctx: ExecutionContext) extends OldEngine.Session {
    private var session: GorSession = _
    private var closed = false

    /** The old session, set up the first time it is asked for. */
    private[scalabridge] def gorSession(): GorSession = synchronized {
      if (closed) throw new IllegalStateException("The old gorpipe session is closed")
      if (session == null) {
        val root  = if (ctx.projectRoot() == null) "" else ctx.projectRoot().toString
        val cache = java.nio.file.Paths.get(System.getProperty("java.io.tmpdir"), "gornew-cache")
        val security = if (ctx.securityContext() == null) "" else ctx.securityContext()
        session = CommandRegistryAdapter.newSession(root, cache.toString, security)
      }
      session
    }

    private def gorContext(): GorContext = gorSession().getGorContext

    private val headers = new OldCommandResolver {
      override def resolve(command: String, inputHeader: java.util.List[String], genomic: Boolean,
                           args: String) =
        new OldCommandHeaderResolver(gorContext()).resolve(command, inputHeader, genomic, args)

      override def openSource(source: String, nor: Boolean): org.gorpipe.gornew.api.DataSource = {
        new org.gorpipe.gornew.adapters.OldQueryDataSource(source,
          () => gorsat.process.PipeInstance.createGorIterator(gorContext()).init(source), nor)
      }
    }

    override def resolver(): OldCommandResolver = headers

    override def planner(): QueryPlanner = new BridgedQueryPlanner(() => gorContext())

    /** Whether an old session was set up and is still open. */
    private[scalabridge] def isOpen: Boolean = synchronized { session != null && !closed }

    override def close(): Unit = synchronized {
      if (closed) return
      closed = true
      if (session != null) {
        try session.close()
        finally {
          // The session's cache is kept by request id until it is let go of here.
          GorSessionCacheManager.invalidateCache(session.getRequestId)
          // Setting up a session makes it the thread's current one; that ends with it.
          if (GorSession.currentSession.get() eq session) GorSession.currentSession.remove()
        }
      }
    }
  }
}
