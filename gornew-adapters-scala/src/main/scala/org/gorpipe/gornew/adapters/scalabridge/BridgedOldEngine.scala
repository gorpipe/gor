package org.gorpipe.gornew.adapters.scalabridge

import org.gorpipe.gor.session.GorContext
import org.gorpipe.gornew.api.ExecutionContext
import org.gorpipe.gornew.parser.OldCommandResolver
import org.gorpipe.gornew.planner.{OldEngine, QueryPlanner}

/**
 * Old gorpipe for gornew queries, registered under META-INF/services so that gornew finds it
 * whenever this module is on the classpath.
 *
 * Each query gets one old session, rooted at the query's project root. It is set up only when the
 * query first uses an old command, so a query of gornew's own commands pays nothing for it.
 */
class BridgedOldEngine extends OldEngine {

  override def session(ctx: ExecutionContext): OldEngine.Session = new OldEngine.Session {
    private lazy val gorContext: GorContext = {
      val root  = if (ctx.projectRoot() == null) "" else ctx.projectRoot().toString
      val cache = java.nio.file.Paths.get(System.getProperty("java.io.tmpdir"), "gornew-cache")
      CommandRegistryAdapter.defaultContext(root, cache.toString)
    }
    private val headers = new OldCommandResolver {
      override def resolve(command: String, inputHeader: java.util.List[String], genomic: Boolean,
                           args: String) =
        new OldCommandHeaderResolver(gorContext).resolve(command, inputHeader, genomic, args)
    }
    override def resolver(): OldCommandResolver = headers
    override def planner(): QueryPlanner = new BridgedQueryPlanner(() => gorContext)
  }
}
