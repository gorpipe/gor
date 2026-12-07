package org.gorpipe.gornew.adapters.scalabridge

import gorsat.Commands.CommandParseUtilities
import org.gorpipe.gornew.logical.OldHeader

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
 *  - column subsets and reorderings (HIDE, TRYHIDE, SELECT, TRYSELECT, COLUMNREORDER,
 *    COLUMNSORT): some or all of the input's columns, unchanged; nothing read;
 *  - row filters on one expression (WHERE, TRYWHERE, UNTIL, THROWIF): every column unchanged;
 *    reads what the expression names;
 *  - rows skipped, cut off or counted (SKIP, TOP, ROWNUM): every column unchanged, ROWNUM
 *    appending the count; nothing read but what ROWNUM groups by;
 *  - appended computed columns (CALC, and CALCIFMISSING when a column is missing): every input
 *    column, then new ones computed from expressions; reads what the expressions name;
 *  - columns appended from columns options name (RANK, GRANNO, COLSPLIT, MAP, MULTIMAP,
 *    INSET): every input column, then new ones; reads the column ranked, split or looked up
 *    by and those the options group by or aggregate;
 *  - rows made many from their own values (SPLIT): the split columns made anew, the rest
 *    copied; reads the split columns;
 *  - and per command where nothing is shared: REPLACE, which makes new values for the columns it
 *    names, reading those and what its expression names.
 *
 * A description has to be right, not just plausible: a column it says is not read may be dropped
 * before the command, which then sees an empty cell. So what is read comes from the command's
 * own arguments, parsed the way the command parses them, and anything that does not fit the
 * family's shape — an output column that is not an input column, say — is left to the generic
 * adapter.
 *
 * A column a command makes is of a type gornew does not know — old gorpipe works it out from the
 * expression — so it is text, and unknown to the column flow.
 */
object OldCommandAdapters {

  /**
   * For each output column the input column it copies (or null), what is read (null: any), and
   * what happens to rows.
   */
  final case class Description(from: util.List[String], reads: util.List[String],
                               rows: OldHeader.Rows = OldHeader.Rows.UNKNOWN)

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
      case "hide" | "tryhide" | "select" | "tryselect" | "columnreorder" | "columnsort" =>
        subset(in, out, nor)

      case "where" | "trywhere" | "until" | "throwif" if out == in =>
        Some(Description(copies(in), expressionReads(args, in), OldHeader.Rows.FILTERED))

      case "skip" | "top" | "first" if out == in =>
        Some(Description(copies(in), new util.ArrayList(), OldHeader.Rows.FILTERED))

      case "rownum" if out.size == in.size + 1 && out.take(in.size) == in =>
        val grouped = CommandParseUtilities
          .columnsOfOptionWithNil(CommandRegistryAdapter.splitArgs(args), "-gc", given.mkString("\t"), nor)
          .map(given(_)).toSet
        val reads = new util.ArrayList[String]()
        in.foreach(n => if (grouped.contains(n)) reads.add(n))
        Some(Description(copies(in :+ null), reads, OldHeader.Rows.PRESERVED))

      case "calcifmissing" | "calc" if out.take(in.size) == in =>
        Some(Description(copies(in ++ Seq.fill(out.size - in.size)(null)),
          expressionReads(args, in), OldHeader.Rows.PRESERVED))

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
        Some(Description(copies(in.map(n => if (targets.contains(n)) null else n)), readsAll,
          OldHeader.Rows.PRESERVED))

      // Each row with columns of its own added, from the column ranked and those grouped by.
      // A bin's rows go on in the order they came when the bin closes; -rmax drops some.
      case "rank" if out.size > in.size && out.take(in.size) == in =>
        optionReads("rank", args, given, nor, Seq("-gc"), Some(if (nor) 0 else 1))
          .map(reads => Description(copies(in ++ Seq.fill(out.size - in.size)(null)), inOrder(in, reads),
            if (hasOption(args, "-rmax")) OldHeader.Rows.UNKNOWN else OldHeader.Rows.PRESERVED))

      // Each row with its bin's aggregates added, from the columns aggregated and grouped by.
      // A bin's rows go on in the order they came when the bin closes; with -range, rows go on
      // as a window around each passes, which is not claimed.
      case "granno" if out.size > in.size && out.take(in.size) == in =>
        optionReads("granno", args, given, nor, Seq("-gc", "-ac", "-sc", "-ic", "-fc"), None)
          .map(reads => Description(copies(in ++ Seq.fill(out.size - in.size)(null)), inOrder(in, reads),
            if (hasOption(args, "-range")) OldHeader.Rows.UNKNOWN else OldHeader.Rows.PRESERVED))

      // Each row with the parts of one column added, read from that column.
      case "colsplit" if out.size > in.size && out.take(in.size) == in =>
        optionReads("colsplit", args, given, nor, Seq(), Some(0))
          .map(reads => Description(copies(in ++ Seq.fill(out.size - in.size)(null)), inOrder(in, reads),
            OldHeader.Rows.PRESERVED))

      // Rows looked up by their -c columns in a file. INSET without -b keeps the rows found (or,
      // with -not, those not); with -b it marks each. MAP with -m keeps every row, one each,
      // filling what was not found; without -m, -not, -l, -cartesian or -ordered (and MULTIMAP)
      // a row can be dropped or made many, which is not claimed.
      case "map" | "multimap" | "inset" if out.take(in.size) == in =>
        val split = CommandRegistryAdapter.splitArgs(args)
        def has(o: String) = CommandParseUtilities.hasOption(split, o)
        val lowered = command.toLowerCase
        val rows =
          if (has("-ordered") || has("-cartesian")) OldHeader.Rows.UNKNOWN
          else if (lowered == "inset") {
            if (out.size == in.size && !has("-b")) OldHeader.Rows.FILTERED
            else if (out.size > in.size && has("-b")) OldHeader.Rows.PRESERVED
            else OldHeader.Rows.UNKNOWN
          } else if (lowered == "map" && has("-m") && !has("-not") && !has("-l")) OldHeader.Rows.PRESERVED
          else OldHeader.Rows.UNKNOWN
        optionReads(lowered, args, given, nor, Seq("-c"), None)
          .map(reads => Description(copies(in ++ Seq.fill(out.size - in.size)(null)), inOrder(in, reads), rows))

      // Each row once for each value in its split columns, which take those values; the rest
      // of the row is copied.
      case "split" if out == in =>
        optionReads("split", args, given, nor, Seq(), Some(0)).map { reads =>
          Description(copies(in.map(n => if (reads.contains(n)) null else n)), inOrder(in, reads))
        }

      case _ => None
    }

  /**
   * The columns a command's options and one of its positional arguments name, parsed as the
   * command parses them, or None if they cannot be: then nothing is claimed.
   */
  private def optionReads(command: String, args: String, given: Seq[String], nor: Boolean,
                          options: Seq[String], positional: Option[Int]): Option[Set[String]] =
    scala.util.Try {
      val info = CommandRegistryAdapter.lookup(command)
      val split = CommandRegistryAdapter.splitArgs(args)
      // The positional arguments, checked as the command checks them; options are read from
      // the arguments as given, as the command reads them.
      val (iargs, _) = CommandParseUtilities.validateCommandArguments(split, info.commandArguments)
      val header = given.mkString("\t")
      val named = options.flatMap(o => CommandParseUtilities.columnsOfOptionWithNil(split, o, header, nor))
      val at = positional.toSeq.flatMap(k => CommandParseUtilities.columnsFromHeader(iargs(k), header, nor))
      (named ++ at).map(given(_)).toSet
    }.toOption

  private def hasOption(args: String, option: String): Boolean =
    CommandParseUtilities.hasOption(CommandRegistryAdapter.splitArgs(args), option)

  private def inOrder(in: Seq[String], reads: Set[String]): util.List[String] = {
    val out = new util.ArrayList[String]()
    in.foreach(n => if (reads.contains(n)) out.add(n))
    out
  }

  /**
   * Some of the input's columns, unchanged, in some order, read by nothing.
   *
   * Only when every output column is an input column by name, and names are not repeated, so the
   * name says which column it is; and for genomic rows only when the position stays in front —
   * moving other columns before it renames Chrom and Pos instead (COLUMNREORDER, COLUMNSORT).
   */
  private def subset(in: Seq[String], out: Seq[String], nor: Boolean): Option[Description] = {
    val inUpper = in.map(_.toUpperCase)
    val outUpper = out.map(_.toUpperCase)
    val positionKept = nor || (out.size >= 2 && out.take(2) == in.take(2))
    if (inUpper.distinct.size != in.size || outUpper.distinct.size != out.size
        || !out.forall(in.contains) || !positionKept) None
    else Some(Description(copies(out), new util.ArrayList(), OldHeader.Rows.PRESERVED))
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
