package org.gorpipe.gornew.adapters.scalabridge

import gorsat.Commands.Analysis
import org.gorpipe.gor.session.GorContext
import org.gorpipe.gornew.api.{DataType, Field, Schema}
import org.gorpipe.gornew.logical.{LogicalPlan, OldCommand}
import org.gorpipe.gornew.physical.PhysicalPlan
import org.gorpipe.gornew.planner.QueryPlanner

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
 * @param gorContext the GOR session context passed to old-engine commands during argument
 *                   validation and execution
 */
class BridgedQueryPlanner(gorContext: GorContext) extends QueryPlanner {

  override def plan(logical: LogicalPlan): PhysicalPlan = logical match {
    case oc: OldCommand => planOldCommand(oc)
    case other          => super.plan(other)
  }

  private def planOldCommand(oc: OldCommand): PhysicalPlan = {
    val child    = plan(oc.input())
    val inSchema = oc.input().schema()
    val header   = schemaToHeader(inSchema)
    val argsStr  = oc.args()
    val argsArr  = if (argsStr == null || argsStr.trim.isEmpty) Array.empty[String]
                   else argsStr.trim.split("\\s+")

    // Probe the command to determine output schema (may change column names/count).
    val info        = CommandRegistryAdapter.lookup(oc.commandName())
    val probeResult = info.init(gorContext, false, header, argsStr, argsArr)
    val outSchema   = if (probeResult != null && probeResult.header != null && probeResult.header.nonEmpty)
                        headerToSchema(probeResult.header, inSchema)
                      else
                        inSchema

    val hasStep = probeResult != null && probeResult.step != null

    // Build the analysis factory. We re-invoke init() at execution time so that each
    // execution gets a fresh Analysis instance with its own state.
    val factory: () => Analysis = if (hasStep) {
      () => {
        val r = info.init(gorContext, false, header, argsStr, argsArr)
        r.step
      }
    } else {
      // Header-only transform (e.g. RENAME) — use a pass-through Analysis; rows are emitted unchanged.
      () => new Analysis() {}
    }

    new OldAnalysisAdapter(child, factory, outSchema)
  }

  /** Convert a [[Schema]] to a tab-separated column-name header expected by old-engine commands. */
  private def schemaToHeader(schema: Schema): String = {
    val sb = new java.lang.StringBuilder()
    var i = 0
    while (i < schema.size()) {
      if (i > 0) sb.append('\t')
      sb.append(schema.field(i).name())
      i += 1
    }
    sb.toString
  }

  /**
   * Convert an old-engine tab-separated column-name header back into a [[Schema]].
   * Column types are preserved from `inSchema` where the name matches; new or renamed
   * columns default to [[DataType.STRING]].
   */
  private def headerToSchema(header: String, inSchema: Schema): Schema = {
    val names  = header.split("\t")
    val fields = names.map { name =>
      val idx = inSchema.indexOf(name)
      val dt  = if (idx >= 0) inSchema.field(idx).`type`() else DataType.STRING
      new Field(name, dt)
    }
    Schema.ordered(java.util.Arrays.asList(fields: _*))
  }
}
