package org.gorpipe.gornew.adapters.scalabridge

import gorsat.Analysis.InferColumnTypes
import gorsat.Commands.RowHeader
import org.gorpipe.gor.model.Row
import org.gorpipe.gor.session.GorContext
import org.gorpipe.gornew.api.{DataType, Schema}
import org.gorpipe.gornew.flow.{ColumnFlowAnalyzer, CommandAdapters, FlowColumn}
import org.gorpipe.gornew.logical.{BinMode, Expressions, Limit, LogicalPlan, Selection, Sort}
import org.gorpipe.gornew.physical.{PhysicalPlan, RowViewExec}

import scala.jdk.CollectionConverters._

/**
 * Plans WHERE, TOP and SORT -c to run as old gorpipe commands over row views, so the data stays
 * in batches while the old command decides which rows go on, and in what order.
 *
 * This is the first step of replacing commands one at a time: a command runs through an adapter
 * until a columnar version of it is worth writing. These three already have columnar versions,
 * which is why they come first — every answer the adapter gives can be checked against one. They
 * will be slower this way than natively; the comparison that matters is with the text bridge,
 * which turns every row of every batch into a string and back.
 *
 * The command sees only what its column flow says it reads, plus Chrom and Pos, which every old
 * row carries, and the row id — each with its type. A command that needs types, as WHERE does,
 * takes a declared type as it stands; for a column whose type is only assumed it is given the
 * type old gorpipe would infer, from the same first rows and by the same code, so a column of
 * numbers in a file without a types line is compared as numbers. A step falls back to the native plan when that cannot work: its
 * input has lost Chrom and Pos to pruning, the predicate cannot be written for the old WHERE (it
 * calls a function), or the old command's header shows it would not hand the id back.
 */
class AdapterPlanner(gorContext: GorContext) extends BridgedQueryPlanner(gorContext) {

  override def plan(logical: LogicalPlan): PhysicalPlan = logical match {
    case s: Selection =>
      viaOldCommand(s, "where", Expressions.toGorWhere(s.predicate()), filter = true)
        .getOrElse(super.plan(s))
    case l: Limit =>
      viaOldCommand(l, "top", l.n().toString, filter = true).getOrElse(super.plan(l))
    case s: Sort if !s.cols().isEmpty =>
      viaOldCommand(s, "sort", sortArgs(s), filter = false).getOrElse(super.plan(s))
    case other => super.plan(other)
  }

  private def viaOldCommand(node: LogicalPlan, command: String, args: String,
                            filter: Boolean): Option[PhysicalPlan] = {
    if (args == null) return None
    val in = node.children().get(0).schema()
    if (!genomic(in)) return None

    val flow = ColumnFlowAnalyzer.analyze(node)
    val typedIn: Seq[FlowColumn] = flow.typedIn(node, 0).asScala.toSeq
    val used = flow.of(node).inputs().get(0).used().asScala
    val shown = (Seq(0, 1) ++ used.map(in.indexOf).filter(_ > 1)).distinct.sorted.toArray
    val names = shown.map(in.field(_).name()) :+ AdapterPlanner.RowId
    val declaredTypes = shown.map(c => typeCode(in.field(c).`type`())) :+ "L"
    // Shown columns whose type is only assumed, by their position in the view.
    val assumed = shown.indices.filter(i => i > 1 && !typedIn(shown(i)).declared()).toArray
    val header = names.mkString("\t")

    val argsArr = args.trim.split("\\s+")
    val info = CommandRegistryAdapter.lookup(command)
    val probe = info.init(gorContext, false, header, args, argsArr)
    // The id has to come back, and nothing else may change: the old command must hand on the
    // very columns it was shown.
    if (probe == null || probe.step == null || probe.header != header) return None

    val needsTypes = probe.step.isTypeInformationNeeded && assumed.nonEmpty
    val sampleRows = if (needsTypes) AdapterPlanner.SampleRows else 0

    val child = plan(node.children().get(0))
    Some(new RowViewExec(child, shown, command + " " + args, header,
      (sample: java.util.List[Row]) => {
        val types = if (needsTypes && !sample.isEmpty) inferred(names, declaredTypes, assumed, sample)
                    else declaredTypes
        new AnalysisRowStep(info.init(gorContext, false, header, args, argsArr).step,
          RowHeader(names, types))
      },
      sampleRows, filter))
  }

  /**
   * The types old gorpipe would give the assumed columns, keeping the declared ones.
   *
   * Old gorpipe works these out by buffering the first rows ahead of any command that needs
   * types; the same code is run here over views of the same rows.
   */
  private def inferred(names: Array[String], declaredTypes: Array[String], assumed: Array[Int],
                       sample: java.util.List[Row]): Array[String] = {
    val infer = InferColumnTypes()
    infer.setRowHeader(RowHeader(names, declaredTypes))
    infer.colsToSet = assumed
    val rows = sample.toArray(new Array[Row](sample.size()))
    infer.analyzeColumnTypes(rows, rows.length)
    if (infer.columnTypes == null) declaredTypes else infer.columnTypes
  }

  /** Chrom and Pos where an old row expects them: first, and Pos a whole number. */
  private def genomic(in: Schema): Boolean =
    in.genomicOrdered() && in.size() >= 2 &&
      (in.field(1).`type`() == DataType.INT || in.field(1).`type`() == DataType.LONG)

  private def typeCode(t: DataType): String = t match {
    case DataType.INT => "I"
    case DataType.LONG => "L"
    case DataType.DOUBLE => "D"
    case DataType.BOOLEAN => "B"
    case _ => "S"
  }

  /** The SORT as old gorpipe writes it: its bin, then -c with each column's order and kind. */
  private def sortArgs(s: Sort): String = {
    val bin = s.mode() match {
      case BinMode.GENOME => "genome"
      case BinMode.CHROM => "chrom"
      case _ => s.window().toString
    }
    val cols = s.cols().asScala.map { c =>
      c.name() + ((c.reverse(), c.numeric()) match {
        case (true, true) => ":rn"
        case (true, false) => ":r"
        case (false, true) => ":n"
        case _ => ""
      })
    }
    s"$bin -c ${cols.mkString(",")}"
  }
}

object AdapterPlanner {
  /** The name the row id is shown under; chosen so as not to meet a real column. */
  val RowId = "__rowid"

  /** How many rows old gorpipe looks at to infer types, and so how many are looked at here. */
  val SampleRows: Int = System.getProperty("gor.gorfiltering.max_rows_buffered", "10000").toInt
}
