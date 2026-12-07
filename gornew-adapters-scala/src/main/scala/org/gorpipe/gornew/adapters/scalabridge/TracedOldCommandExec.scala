package org.gorpipe.gornew.adapters.scalabridge

import gorsat.Commands.Analysis
import org.gorpipe.gor.model.{Row, RowBase}
import org.gorpipe.gornew.api._
import org.gorpipe.gornew.logical.OldHeader
import org.gorpipe.gornew.physical.{PhysicalPlan, SelectionVectorBatch}

import java.util
import java.util.NoSuchElementException
import java.util.concurrent.atomic.AtomicLong

/**
 * An old gorpipe command whose rows can be traced back to the input rows they came from: one
 * output row for each input row, in order (REPLACE, ROWNUM; RANK and GRANNO, which hand a bin's
 * rows on when the bin closes), or one or none for each as it comes (TRYWHERE, SKIP).
 *
 * Such a command is shown only what it reads. It is set up against the full header it was
 * described with — so an argument naming columns by number or by range means what it meant — but
 * every cell it does not read is left empty, so a row costs the text of a few cells rather than
 * of all of them. Its output is then put together from two places: every column it hands on
 * unchanged is the input's own vector, or a selection over it when rows were dropped, and only
 * the columns it makes are taken from the text it wrote.
 *
 * The claim about rows is checked as the command runs, so that values are never paired with the
 * wrong rows. A command passing every row on may do so later than it took it: the rows it hands
 * out are paired with the input rows in order, an input batch going on once all its rows have
 * been answered, and the query fails if more rows come out than went in, fewer by the end, or
 * one at another position than the row it is paired with. A
 * command keeping some rows must answer each row as it takes it.
 *
 * A batch of the line model holds each row as a line already; when the command sees every input
 * column in place, that line is handed over as it is, which is cheaper than leaving cells out.
 *
 * @param header  what old gorpipe said about the command when the query was parsed
 * @param layout  for each column of the described header, where it is in the input, or -1
 */
final class TracedOldCommandExec(
    input: PhysicalPlan,
    analysisFactory: () => Analysis,
    outputSchema: Schema,
    header: OldHeader,
    layout: Array[Int],
    label: String,
    infer: Array[Int] = Array.emptyIntArray
) extends PhysicalPlan {

  /** Given every column's type as the input declares it. */
  def this(input: PhysicalPlan, analysisFactory: () => Analysis, outputSchema: Schema, header: OldHeader,
           layout: Array[Int], label: String) =
    this(input, analysisFactory, outputSchema, header, layout, label, Array.emptyIntArray)

  require(header.described() && header.rows() != OldHeader.Rows.UNKNOWN,
    "A traced command needs a description and a claim about its rows")

  private val described: util.List[String] = header.in()
  private val width = described.size()

  /** Which described columns the command reads, and so is shown; Chrom and Pos always. */
  private val shown: Array[Boolean] = Array.tabulate(width) { k =>
    layout(k) >= 0 && (k < 2 || header.reads() == null || header.reads().contains(described.get(k)))
  }

  /** For each output column, the input column it carries, or -1 for one the command makes. */
  private val carried: Array[Int] = {
    val taken = new Array[Boolean](width)
    Array.tabulate(header.out().size()) { j =>
      val source = header.from().get(j)
      var k = 0
      while (k < width && (source == null || taken(k) || described.get(k) != source)) k += 1
      if (k < width && layout(k) >= 0) { taken(k) = true; layout(k) } else -1
    }
  }

  /**
   * The output columns not carried from the input, as positions in the output: those the
   * command makes, and those it would carry but that were dropped before it, which nothing
   * after it reads and which are left empty.
   */
  private val made: Array[Int] = carried.indices.filter(carried(_) < 0).toArray
  private val madeSchema: Schema = outputSchema.project(made)
  /** For each of `made`, whether its values are the command's, rather than left empty. */
  private val fromCommand: Array[Boolean] = made.map(j => header.from().get(j) == null)
  private val anyFromCommand = fromCommand.contains(true)

  /** Whether every input column reaches the command where the described header has it. */
  private val inPlace: Boolean = OldAnalysisAdapter.isIdentity(layout)

  private val preserved = header.rows() == OldHeader.Rows.PRESERVED
  require(preserved || !anyFromCommand, "A command that drops rows cannot also make columns here")

  private val rowsOutCount = new AtomicLong()

  override def schema(): Schema = outputSchema

  override def children(): util.List[PhysicalPlan] = util.List.of(input)

  override def rowsOut(): Long = rowsOutCount.get()

  override def toString: String = s"TracedOldCommandExec($label | sees ${
    (0 until width).filter(shown(_)).map(described.get(_)).mkString(",")})"

  override def execute(ctx: ExecutionContext): CloseableBatchIterator = {
    val inSchema = input.schema()
    val sink = new SinkAnalysis()
    val head = analysisFactory() | sink
    val inner = new OldAnalysisAdapter.Ahead(input.execute(ctx))
    try {
      head.setRowHeader(OldAnalysisAdapter.typedHeader(
        OldAnalysisAdapter.rowHeaderOf(inSchema, described, layout, false), inner, layout, false, infer))
      head.securedSetup(null)
    } catch {
      case e: Throwable => inner.close(); throw e
    }
    new TracedIterator(inner, head, sink, ctx.rowModel())
  }

  private final class TracedIterator(inner: CloseableBatchIterator, head: Analysis,
                                     sink: SinkAnalysis, model: RowModel)
      extends CloseableBatchIterator {

    private val line = new java.lang.StringBuilder()
    private var pending: RecordBatch = _
    /** Input batches whose rows the command has taken, oldest first, not all answered yet. */
    private val waiting = new util.ArrayDeque[Waiting]()
    private var finished = false
    private var closed = false

    override def hasNext: Boolean = {
      if (closed) return false
      while (pending == null && (!finished || !waiting.isEmpty)) {
        if (!waiting.isEmpty && waiting.peekFirst().done) pending = answered(waiting.pollFirst())
        else if (finished) throw new IllegalStateException(s"$label handed out " +
          s"${waiting.peekFirst().got} rows for an input batch of ${waiting.peekFirst().rows} by the end")
        // A command with all the rows it wants (FIRST, UNTIL) is asked for no more.
        else if (!head.wantsNoMore && inner.hasNext) {
          val b = inner.next()
          pending = if (preserved) { take(b); null } else traced(b)
        }
        else finish()
      }
      pending != null
    }

    override def next(): RecordBatch = {
      if (!hasNext) throw new NoSuchElementException
      val b = pending
      pending = null
      rowsOutCount.addAndGet(b.rowCount())
      b
    }

    override def close(): Unit = {
      if (closed) return
      closed = true
      try {
        if (pending != null) pending.close()
        while (!waiting.isEmpty) waiting.pollFirst().batch.close()
        if (!finished) {
          finished = true
          head.securedFinish(null)
        }
      } finally inner.close()
    }

    private def finish(): Unit = {
      finished = true
      head.securedFinish(null)
      if (preserved) pair()
      else if (sink.size > 0) {
        val n = sink.size
        sink.clear()
        throw new IllegalStateException(s"$label handed out $n rows at the end; it was taken to " +
          "pass each row on as it came")
      }
    }

    /** Feeds a batch to a command that passes every row on, whenever it does. */
    private def take(b: RecordBatch): Unit = {
      if (b.rowCount() == 0) {
        b.close()
        return
      }
      val w = new Waiting(b, if (anyFromCommand) new Array[Row](b.rowCount()) else null)
      waiting.addLast(w)
      var r = 0
      while (r < w.rows) {
        head.process(rowOf(b, r))
        r += 1
      }
      pair()
      // A row-preserving command answers every row it is given: one that stops wanting rows
      // part way through a batch would leave rows of it unanswered, and fails at the end.
    }

    /** Pairs the rows the command has handed out with the input rows not yet answered, in order. */
    private def pair(): Unit = {
      var i = 0
      val it = waiting.iterator()
      var w: Waiting = null
      while (i < sink.size) {
        while ((w == null || w.done) && it.hasNext) w = it.next()
        if (w == null || w.done) {
          val extra = sink.size - i
          sink.clear()
          throw new IllegalStateException(s"$label handed out $extra rows more than it was given; " +
            "it was taken to give exactly one for each")
        }
        val out = sink(i)
        // Rows are paired by order alone; one at another position shows that order was not kept.
        if (out.pos != w.batch.column(1).getInt(w.got)) {
          sink.clear()
          throw new IllegalStateException(s"$label handed out a row at position ${out.pos} for " +
            s"one at ${w.batch.column(1).getInt(w.got)}; it was taken to keep the rows' order")
        }
        if (w.outRows != null) w.outRows(w.got) = out
        w.got += 1
        i += 1
      }
      sink.clear()
    }

    /** A batch all of whose rows have been answered, put together. */
    private def answered(w: Waiting): RecordBatch = {
      var ok = false
      try {
        val result = assemble(w.batch, w.outRows, w.rows)
        ok = true
        result
      } finally if (!ok) w.batch.close()
    }

    /** Runs one input batch through a command that keeps rows; null when no row of it went on. */
    private def traced(b: RecordBatch): RecordBatch = {
      var ok = false
      try {
        val n = b.rowCount()
        val selection = new Array[Int](n)
        var kept = 0
        var r = 0
        while (r < n && !head.wantsNoMore) {
          head.process(rowOf(b, r))
          val got = sink.size
          if (got > 1) {
            throw new IllegalStateException(s"$label gave $got rows for one input row; it was " +
              "taken to give one or none")
          }
          if (got == 1) {
            selection(kept) = r
            kept += 1
            sink.clear()
          }
          r += 1
        }
        if (kept == 0) {
          b.close()
          ok = true
          return null
        }
        val base = if (kept == n) b else SelectionVectorBatch.of(b, selection, kept)
        val result = assemble(base, null, kept)
        ok = true
        result
      } finally if (!ok) b.close()
    }

    /** The output: the input's own vectors for carried columns, the command's text for the rest. */
    private def assemble(base: RecordBatch, outRows: Array[Row], n: Int): RecordBatch = {
      val parents = new util.ArrayList[RecordBatch](2)
      parents.add(base)
      val madeBatch = if (made.isEmpty) null else {
        val m = buildMade(outRows, n)
        parents.add(m)
        m
      }
      val columns = new util.ArrayList[ColumnVector](carried.length)
      var j = 0
      var nextMade = 0
      while (j < carried.length) {
        if (carried(j) >= 0) columns.add(base.column(carried(j)))
        else {
          columns.add(madeBatch.column(nextMade))
          nextMade += 1
        }
        j += 1
      }
      DerivedRecordBatch.of(outputSchema, columns, n, parents)
    }

    private def buildMade(rows: Array[Row], n: Int): RecordBatch = {
      val builder = model.newBuilder(madeSchema, n)
      try {
        var i = 0
        while (i < n) {
          val row = if (rows == null) null else rows(i)
          var m = 0
          while (m < made.length) {
            if (!fromCommand(m)) builder.setNull(m, i)
            else {
              val col = made(m)
              val text: CharSequence =
                if (col == 0) row.chr else if (col == 1) Integer.toString(row.pos) else row.colAsString(col)
              builder.setFromText(m, i, if (text == null) "" else text.toString)
            }
            m += 1
          }
          i += 1
        }
        builder.build(n)
      } finally builder.close()
    }

    /** Row `r` as the command sees it: its line, or the cells it reads with the rest left empty. */
    private def rowOf(b: RecordBatch, r: Int): Row = {
      if (inPlace) {
        val whole = OldAnalysisAdapter.lineOf(b, r, width)
        if (whole != null) return new RowBase(whole)
      }
      line.setLength(0)
      var k = 0
      while (k < width) {
        if (k > 0) line.append('\t')
        if (shown(k)) {
          val v = b.column(layout(k))
          if (!v.isNull(r)) v.appendTo(line, r)
        }
        k += 1
      }
      new RowBase(line.toString)
    }
  }

  /** An input batch held until the command has answered each of its rows. */
  private final class Waiting(val batch: RecordBatch, val outRows: Array[Row]) {
    val rows: Int = batch.rowCount()
    var got = 0
    def done: Boolean = got == rows
  }
}
