package org.gorpipe.gornew.adapters.scalabridge

import gorsat.Commands.Analysis
import org.gorpipe.gor.session.GorContext
import org.gorpipe.gornew.api.Schema
import org.gorpipe.gornew.logical.{LogicalPlan, OldCommand}
import org.gorpipe.gornew.physical.PhysicalPlan
import org.gorpipe.gornew.planner.QueryPlanner

import scala.jdk.CollectionConverters._

/**
 * A query planner that handles all logical nodes supported by [[QueryPlanner]], and additionally
 * maps [[OldCommand]] nodes to the old gorpipe Analysis engine via [[OldAnalysisAdapter]].
 *
 * Any pipe command that is not natively re-implemented in gornew falls through the parser as an
 * `OldCommand` node. `BridgedQueryPlanner` looks up that command in the old gorpipe registry
 * (via [[CommandRegistryAdapter]]) and wraps it in an `OldAnalysisAdapter`, so the old execution
 * model is transparently bridged into the new physical plan.
 *
 * Commands that are purely header-transforming (e.g. RENAME, which returns a null Analysis step)
 * are handled by passing rows through unchanged while updating the output schema to reflect the
 * new column names.
 *
 * @param contextOf gives the GOR session context passed to old-engine commands during argument
 *                  validation and execution; asked for only when a query has an old command
 */
class BridgedQueryPlanner(contextOf: () => GorContext) extends QueryPlanner {

  def this(gorContext: GorContext) = this(() => gorContext)

  protected lazy val gorContext: GorContext = contextOf()

  override def plan(logical: LogicalPlan): PhysicalPlan = logical match {
    case oc: OldCommand => planOldCommand(oc)
    case other          => super.plan(other)
  }

  private def planOldCommand(oc: OldCommand): PhysicalPlan = {
    val child    = plan(oc.input())
    val inSchema = oc.input().schema()
    val argsStr  = oc.args()
    val argsArr  = if (argsStr == null || argsStr.trim.isEmpty) Array.empty[String]
                   else argsStr.trim.split("\\s+")

    // The header old gorpipe gives: as the parser asked for it, or asked for now. Its schema
    // takes the types from the input, so a column a header-only command renamed keeps its type.
    val oldHeader = Option(oc.header()).getOrElse(
      OldCommandHeaderResolver.resolve(gorContext, oc.commandName(), inSchema, argsStr))
    val outSchema = oldHeader.schema(inSchema)

    // A command that only renames columns hands the input's batches on under the new names;
    // old gorpipe has nothing to do with the rows.
    if (oldHeader.headerOnly()) return QueryPlanner.renamed(child, outSchema)

    // The command is set up for the header it was described with when the query was parsed.
    // The optimizer may since have dropped input columns nothing needs — only ever ones the
    // command's adapter said it does not read — so each row is laid out to that header, with an
    // empty cell where a column was dropped.
    // NOR rows reach old gorpipe behind two placeholder columns, as old gorpipe runs them.
    val described = oldHeader.in()
    val nor = !inSchema.genomicOrdered()
    val given = if (nor) OldCommandHeaderResolver.NorPrefix ++ described.asScala else described.asScala
    val oldHeaderText = given.mkString("\t")
    val layout = OldAnalysisAdapter.layout(described, inSchema)

    // Build the analysis factory. We re-invoke init() at execution time so that each
    // execution gets a fresh Analysis instance with its own state.
    val info = CommandRegistryAdapter.lookup(oc.commandName())
    val factory: () => Analysis = () => {
      val r = info.init(gorContext, nor, oldHeaderText, argsStr, argsArr)
      if (r != null && r.step != null) r.step else new Analysis() {}
    }

    new OldAnalysisAdapter(child, factory, outSchema, described, layout,
      org.gorpipe.gornew.api.Batches.rows(), nor)
  }
}
