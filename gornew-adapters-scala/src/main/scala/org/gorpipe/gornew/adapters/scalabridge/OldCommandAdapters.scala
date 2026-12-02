package org.gorpipe.gornew.adapters.scalabridge

import gorsat.Commands.CommandParseUtilities
import org.gorpipe.gornew.api.Schema
import org.gorpipe.gornew.flow._
import org.gorpipe.gornew.logical.{LogicalPlan, OldCommand}

import java.util
import scala.jdk.CollectionConverters._

/**
 * Column flows for old gorpipe commands that do more than rename columns.
 *
 * The command itself still runs on old gorpipe unchanged; these only say what it does with
 * columns, so that pruning and typing can go through it instead of stopping there. Every one is
 * built from the header old gorpipe gave when the query was parsed, and falls back on the generic
 * adapter — every column read, nothing known of the output — for anything it does not recognise.
 *
 * Adapters are grouped by what the commands have in common, most general first:
 *  - [[ColumnSubset]]: commands that hand on some of their input's columns, unchanged (HIDE,
 *    TRYHIDE);
 *  - [[AppendsComputed]]: commands that hand on every column and add some computed from an
 *    expression (CALCIFMISSING, when a column is missing);
 *  - and per command where nothing is shared: [[ReplaceAdapter]] for REPLACE.
 *
 * A column an old command computes is new, and of a type gornew does not know: old gorpipe works
 * the type out from the expression. It is described as unknown, so nothing downstream takes its
 * type for granted.
 */
object OldCommandAdapters {

  private lazy val registered: Unit = {
    val subset = new ColumnSubset
    CommandAdapters.register("hide", subset)
    CommandAdapters.register("tryhide", subset)
    CommandAdapters.register("calcifmissing", new AppendsComputed)
    CommandAdapters.register("replace", new ReplaceAdapter)
  }

  /** Registers the adapters with gornew; idempotent. */
  def ensureRegistered(): Unit = registered

  private def names(s: Schema): util.List[String] = {
    val out = new util.ArrayList[String](s.size())
    var i = 0
    while (i < s.size()) { out.add(s.field(i).name()); i += 1 }
    out
  }

  /** The step as an old command old gorpipe described, or None for anything else. */
  private def described(step: LogicalPlan): Option[OldCommand] = step match {
    case o: OldCommand if o.header() != null => Some(o)
    case _                                   => None
  }

  /**
   * The input columns an old gorpipe expression reads, in the input's order, or every column if
   * that cannot be told from its text.
   *
   * An expression names the columns it reads, so any input column whose name appears in it as a
   * word is taken as read — inside a quoted string too, which can only claim too much. It can
   * also reach columns without naming them: by number (`#3`, `$3`), the whole row (`#rc`), or a
   * list of names or patterns (COLS2LIST). An expression that does any of that reads everything.
   */
  def expressionReads(expression: String, in: Schema): util.List[String] = {
    val all = names(in)
    val upper = expression.toUpperCase
    if (expression.contains("#") || expression.contains("$") || upper.contains("COLS2LIST")) return all
    val words = "[A-Za-z_][A-Za-z0-9_]*".r.findAllIn(expression).map(_.toUpperCase).toSet
    val out = new util.ArrayList[String]()
    all.asScala.foreach(n => if (words.contains(n.toUpperCase)) out.add(n))
    out
  }

  /** Chrom and Pos, plus `more`, in the input's order: an old command always reads a row's position. */
  private def withPosition(in: Schema, more: util.Collection[String]): util.List[String] = {
    val wanted = new util.HashSet[String]()
    more.asScala.foreach(n => wanted.add(n.toUpperCase))
    val out = new util.ArrayList[String]()
    var i = 0
    while (i < in.size()) {
      val n = in.field(i).name()
      if (i < 2 || wanted.contains(n.toUpperCase)) out.add(n)
      i += 1
    }
    out
  }

  /**
   * Each output column of these names carried from the input column of that name.
   *
   * The input may have fewer columns than the command was described with: the optimizer drops
   * what nothing needs, and the command is fed an empty cell in its place. An output column whose
   * input column was dropped is therefore unknown — it is empty, not the column's values.
   */
  private def carriedByName(in: Schema, outNames: Seq[String]): util.List[OutColumn] = {
    val taken = new Array[Boolean](in.size())
    val out = new util.ArrayList[OutColumn]()
    for (name <- outNames) {
      var k = 0
      while (k < in.size() && (taken(k) || in.field(k).name() != name)) k += 1
      if (k == in.size()) out.add(OutColumn.unknown(name))
      else {
        taken(k) = true
        out.add(OutColumn.carried(name, new ColumnRef(0, k, name)))
      }
    }
    out
  }

  private def flow(step: OldCommand, in: Schema, used: util.List[String],
                   out: util.List[OutColumn]): StepFlow =
    new StepFlow(step.commandName().toLowerCase, step.toString,
      util.List.of(new InputFlow(names(in), used)), out, RowEffect.PRESERVED)

  /** HIDE, TRYHIDE: some of the input's columns, unchanged; only the position is read. */
  final class ColumnSubset extends CommandAdapter {
    override def flow(step: LogicalPlan, inputs: util.List[Schema]): StepFlow = {
      val in = inputs.get(0)
      described(step).map { o =>
        OldCommandAdapters.flow(o, in, withPosition(in, util.List.of()),
          carriedByName(in, o.header().out().asScala.toSeq))
      }.getOrElse(CommandAdapters.generic().flow(step, inputs))
    }
  }

  /**
   * CALCIFMISSING: every input column, then the missing ones computed from expressions. The
   * expressions are the last argument, after the column names.
   */
  final class AppendsComputed extends CommandAdapter {
    override def flow(step: LogicalPlan, inputs: util.List[Schema]): StepFlow = {
      val in = inputs.get(0)
      described(step).flatMap { o =>
        val described = o.header().in().asScala.toSeq
        val outNames = o.header().out().asScala.toSeq
        if (outNames.take(described.size) != described) None
        else {
          val out = carriedByName(in, described)
          outNames.drop(described.size).foreach(n => out.add(OutColumn.unknown(n)))
          Some(OldCommandAdapters.flow(o, in, withPosition(in, expressionReads(o.args(), in)), out))
        }
      }.getOrElse(CommandAdapters.generic().flow(step, inputs))
    }
  }

  /**
   * REPLACE cols expr: the named columns get the expression's value, the rest are handed on. It
   * reads the columns it replaces — the expression may use the value it replaces — and those
   * the expression names.
   */
  final class ReplaceAdapter extends CommandAdapter {
    override def flow(step: LogicalPlan, inputs: util.List[Schema]): StepFlow = {
      val in = inputs.get(0)
      described(step).flatMap { o =>
        val args = o.args().trim
        val sp = args.indexOf(' ')
        val described = o.header().in()
        if (sp < 0 || o.header().out() != described) None
        else {
          val targets = CommandParseUtilities
            .columnsFromHeader(args.substring(0, sp), String.join("\t", described)).toSet
          val used = new util.ArrayList[String](expressionReads(args.substring(sp + 1), in))
          val out = new util.ArrayList[OutColumn]()
          val kept = carriedByName(in, described.asScala.toSeq)
          var i = 0
          while (i < described.size()) {
            val n = described.get(i)
            if (targets.contains(i)) {
              used.add(n)
              out.add(OutColumn.unknown(n))
            } else out.add(kept.get(i))
            i += 1
          }
          Some(OldCommandAdapters.flow(o, in, withPosition(in, used), out))
        }
      }.getOrElse(CommandAdapters.generic().flow(step, inputs))
    }
  }
}
