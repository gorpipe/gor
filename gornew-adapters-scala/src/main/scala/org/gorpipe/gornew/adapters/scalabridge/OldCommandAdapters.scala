package org.gorpipe.gornew.adapters.scalabridge

import gorsat.Commands.CommandParseUtilities

import java.util

/**
 * What old gorpipe commands do with columns, beyond the header they give.
 *
 * The command itself still runs on old gorpipe unchanged; this only says, for the header it was
 * described with, which input column each output column copies unchanged and which input columns
 * it reads, so that pruning and typing can go through it instead of stopping there (see
 * `OldHeader`). A command nothing here recognises is left to the generic adapter: every column
 * read, nothing known of its output.
 *
 * Described by what the commands have in common, most general first:
 *  - column subsets (HIDE, TRYHIDE): some of the input's columns, unchanged; nothing read;
 *  - appended computed columns (CALCIFMISSING, when a column is missing): every input column,
 *    then new ones computed from expressions; reads what the expressions name;
 *  - and per command where nothing is shared: REPLACE, which makes new values for the columns it
 *    names, reading those and what its expression names.
 *
 * A column a command makes is of a type gornew does not know — old gorpipe works it out from the
 * expression — so it is text, and unknown to the column flow.
 */
object OldCommandAdapters {

  /** For each output column the input column it copies (or null), and what is read (null: any). */
  final case class Description(from: util.List[String], reads: util.List[String])

  /**
   * What `command` does with columns, given the input header `in` and the header `out` old
   * gorpipe answered, or None if that is not known here.
   *
   * @param given the header old gorpipe was handed, which for NOR input starts with the two
   *              placeholder columns old gorpipe adds
   */
  def describe(command: String, in: Seq[String], out: Seq[String], args: String,
               given: Seq[String], nor: Boolean): Option[Description] =
    command.toLowerCase match {
      case "hide" | "tryhide" =>
        Some(Description(copies(out.map(n => if (in.contains(n)) n else null)), new util.ArrayList()))

      case "calcifmissing" if out.take(in.size) == in =>
        Some(Description(copies(in ++ Seq.fill(out.size - in.size)(null)),
          expressionReads(args, in)))

      case "replace" if out == in && args.trim.indexOf(' ') > 0 =>
        val trimmed = args.trim
        val sp = trimmed.indexOf(' ')
        val targets = CommandParseUtilities
          .columnsFromHeader(trimmed.substring(0, sp), given.mkString("\t"), nor)
          .map(given(_)).toSet
        val reads = expressionReads(trimmed.substring(sp + 1), in)
        val readsAll = if (reads == null) null else {
          val r = new util.ArrayList[String]()
          in.foreach(n => if (reads.contains(n) || targets.contains(n)) r.add(n))
          r
        }
        Some(Description(copies(in.map(n => if (targets.contains(n)) null else n)), readsAll))

      case _ => None
    }

  private def copies(names: Seq[String]): util.List[String] = {
    val out = new util.ArrayList[String](names.size)
    names.foreach(out.add)
    out
  }

  /**
   * The input columns an old gorpipe expression reads, in the input's order, or null if that
   * cannot be told from its text.
   *
   * An expression names the columns it reads, so any input column whose name occurs anywhere in
   * its text, ignoring case, is taken as read. That claims too much — a column named A is "read"
   * by any expression with an a in it — which only costs an optimization, where splitting the
   * text into words would miss names that are not words: 1000G_AF, gnomAD.AF. An expression can
   * also reach columns without naming them: by number (`#3`, `$3`), the whole row (`#rc`), or a
   * list of names or patterns (COLS2LIST). An expression that does any of that may read anything.
   */
  def expressionReads(expression: String, in: Seq[String]): util.List[String] = {
    val upper = expression.toUpperCase
    if (expression.contains("#") || expression.contains("$") || upper.contains("COLS2LIST")) return null
    val out = new util.ArrayList[String]()
    in.foreach(n => if (upper.contains(n.toUpperCase)) out.add(n))
    out
  }
}
