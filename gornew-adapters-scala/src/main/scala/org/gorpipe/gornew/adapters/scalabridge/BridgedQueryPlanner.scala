package org.gorpipe.gornew.adapters.scalabridge

import gorsat.Commands.Analysis
import org.gorpipe.gor.session.GorContext
import org.gorpipe.gornew.api.Schema
import org.gorpipe.gornew.flow.ColumnFlowAnalyzer
import org.gorpipe.gornew.logical.{LogicalPlan, OldCommand, OldHeader}
import org.gorpipe.gornew.physical.{PhysicalPlan, ProjectionExec}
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
    val argsArr  = CommandRegistryAdapter.splitArgs(argsStr)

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

    // Columns picked and reordered, each row passed on: nothing for old gorpipe to do. NOR rows
    // too — a pick of columns needs none of the placeholder columns old gorpipe would add.
    if (oldHeader.described() && !oldHeader.from().contains(null) &&
        oldHeader.rows() == OldHeader.Rows.PRESERVED) {
      projection(child, oldHeader, layout, outSchema).foreach(p => return p)
    }

    // A command known to pass each row on, keeping or dropping it, is shown only what it reads
    // and only gives back what it makes; the rest comes from the input as it is.
    if (traceable(oldHeader, nor)) {
      return new TracedOldCommandExec(child, factory, outSchema, oldHeader, layout,
        oc.commandName() + " " + argsStr, inferred(oc, factory, layout, nor))
    }

    new OldAnalysisAdapter(child, factory, outSchema, described, layout,
      OldAnalysisAdapter.QueryBatchSize, nor, inferred(oc, factory, layout, nor))
  }

  /**
   * The columns, as positions in the described header, whose types the command is to be given as
   * old gorpipe would infer them: for a command that needs types, those of the columns it gets
   * whose type gornew only assumes. Old gorpipe's Chrom and Pos are always typed.
   */
  private def inferred(oc: OldCommand, factory: () => Analysis, layout: Array[Int],
                       nor: Boolean): Array[Int] = {
    val typed = ColumnFlowAnalyzer.analyze(oc).typedIn(oc, 0)
    val assumed = layout.indices
      .filter(k => (nor || k > 1) && layout(k) >= 0 && !typed.get(layout(k)).declared()).toArray
    // Setting the command up can mean reading files (MAP, INSET), so it is asked only if need be.
    if (assumed.isEmpty || !factory().isTypeInformationNeeded) Array.emptyIntArray else assumed
  }

  /**
   * Whether the command's output rows can be traced to its input rows, so it can be run on the
   * cells it reads alone. Not for NOR rows, whose two placeholder columns old gorpipe adds.
   */
  private def traceable(h: OldHeader, nor: Boolean): Boolean =
    !nor && h.described() && (h.rows() == OldHeader.Rows.PRESERVED ||
      (h.rows() == OldHeader.Rows.FILTERED && !h.from().contains(null)))

  /** The output as input columns picked by name, if every one is still in the input. */
  private def projection(child: PhysicalPlan, h: OldHeader, layout: Array[Int],
                         outSchema: Schema): Option[PhysicalPlan] = {
    val described = h.in()
    val taken = new Array[Boolean](described.size())
    val indexes = new Array[Int](h.out().size())
    var j = 0
    while (j < indexes.length) {
      val source = h.from().get(j)
      var k = 0
      while (k < described.size() && (taken(k) || described.get(k) != source)) k += 1
      if (k == described.size() || layout(k) < 0) return None
      taken(k) = true
      indexes(j) = layout(k)
      j += 1
    }
    Some(new ProjectionExec(child, indexes, outSchema))
  }
}
