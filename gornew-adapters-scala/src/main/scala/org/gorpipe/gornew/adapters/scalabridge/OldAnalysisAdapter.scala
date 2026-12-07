package org.gorpipe.gornew.adapters.scalabridge

import gorsat.Commands.{Analysis, RowHeader}
import org.gorpipe.gor.model.{Row, RowBase}
import org.gorpipe.gornew.api._
import org.gorpipe.gornew.physical.{PhysicalExpr, PhysicalPlan}

import java.util
import java.util.NoSuchElementException
import java.util.concurrent.atomic.AtomicLong
import scala.collection.mutable

/**
 * Bridges any `gorsat.Commands.Analysis` (the trait used by all 111 old gorpipe pipe commands)
 * into a gornew `PhysicalPlan`. This is the single Scala-touching adapter; everything else in gornew
 * stays Java.
 *
 * Behaviour:
 *  - Pulls batches from `input`, materialises each row as an old-engine `Row`, and feeds it through
 *    the supplied `Analysis` chain.
 *  - A trailing capturing `SinkAnalysis` collects whatever the chain emits.
 *  - Captured rows are repackaged into `RecordBatch`es of `outBatchSize` rows — the query's batch
 *    size when that is `OldAnalysisAdapter.QueryBatchSize` — and yielded downstream.
 *  - On upstream end, `securedFinish` is invoked so the chain can flush any buffered state, and the
 *    remainder is emitted as a final batch.
 *
 * The `outputSchema` must match the columns the Analysis chain produces — the caller knows this
 * from the old command's metadata.
 */
final class OldAnalysisAdapter(
    input: PhysicalPlan,
    analysisFactory: () => Analysis,
    outputSchema: Schema,
    oldHeader: util.List[String],
    layout: Array[Int],
    outBatchSize: Int,
    nor: Boolean = false,
    infer: Array[Int] = Array.emptyIntArray
) extends PhysicalPlan {

  /** Fed the input's own header, filling batches of `outBatchSize` rows. */
  def this(input: PhysicalPlan, analysisFactory: () => Analysis, outputSchema: Schema, outBatchSize: Int) =
    this(input, analysisFactory, outputSchema, null, null, outBatchSize, false)

  /** Fed the input's own header. */
  def this(input: PhysicalPlan, analysisFactory: () => Analysis, outputSchema: Schema) =
    this(input, analysisFactory, outputSchema, null, null, OldAnalysisAdapter.QueryBatchSize, false)

  private val rowsOutCount = new AtomicLong()

  override def schema(): Schema = outputSchema

  override def children(): util.List[PhysicalPlan] = util.List.of(input)

  override def rowsOut(): Long = rowsOutCount.get()

  override def toString: String = "OldAnalysisAdapter"

  override def execute(ctx: ExecutionContext): CloseableBatchIterator = {
    val inSchema = input.schema()
    val analysis = analysisFactory()
    val sink = new SinkAnalysis()
    val head = analysis | sink
    val inner = new OldAnalysisAdapter.Ahead(input.execute(ctx))
    try {
      head.setRowHeader(OldAnalysisAdapter.typedHeader(rowHeaderOf(inSchema), inner, layout, nor, infer))
      head.securedSetup(null)
    } catch {
      case e: Throwable => inner.close(); throw e
    }
    val batchRows = if (outBatchSize > 0) outBatchSize else ctx.defaultBatchSize()
    new BridgeIterator(inner, head, sink, inSchema, ctx.rowModel(), batchRows)
  }

  /** The header the command sees: the one it was described with, typed from the input. */
  private def rowHeaderOf(schema: Schema): RowHeader =
    OldAnalysisAdapter.rowHeaderOf(schema, oldHeader, layout, nor)

  private final class BridgeIterator(
      inner: CloseableBatchIterator,
      head: Analysis,
      sink: SinkAnalysis,
      inSchema: Schema,
      model: RowModel,
      outBatchSize: Int
  ) extends CloseableBatchIterator {

    /** Rows old gorpipe has emitted and not yet handed on, from `from`. */
    private val pending = new mutable.ArrayBuffer[Row]()
    private var from = 0
    /** One row of input text at a time, reused. */
    private val line = new java.lang.StringBuilder()
    /** Where one row's bytes are gathered, reused. */
    private val rowBytes = new RowBytes
    /** Where one output row's bytes are gathered, reused. */
    private val outBytes = new RowBytes
    private var upstreamDone = false
    private var finished = false
    private var closed = false

    override def hasNext: Boolean = {
      if (closed) return false
      ensurePending()
      from < pending.length
    }

    override def next(): RecordBatch = {
      if (!hasNext) throw new NoSuchElementException
      val to = math.min(pending.length, from + outBatchSize)
      val batch = buildBatch(pending, from, to, outputSchema, model, outBytes)
      from = to
      rowsOutCount.addAndGet(batch.rowCount())
      batch
    }

    override def close(): Unit = {
      if (closed) return
      closed = true
      try {
        if (!finished) {
          head.securedFinish(null)
          finished = true
        }
      } finally {
        inner.close()
      }
    }

    private def ensurePending(): Unit = {
      if (from > 0 && pending.length - from < outBatchSize) {
        // Drop what was handed on before more is added; fewer than a batch remain.
        pending.remove(0, from)
        from = 0
      }
      while (pending.length - from < outBatchSize && !upstreamDone) {
        // A command with all the rows it wants (FIRST, UNTIL) is asked for no more.
        if (!head.wantsNoMore && inner.hasNext) {
          val b = inner.next()
          // The rows are copied out as text, so the batch is done with once they are fed in;
          // under the Arrow model it holds memory that has to be given back.
          try {
            if (!feedLaidOut(b)) {
              var r = 0
              while (r < b.rowCount() && !head.wantsNoMore) {
                head.process(toOldRow(b, r, inSchema, line, rowBytes))
                r += 1
              }
            }
          } finally {
            b.close()
          }
          drainSinkInto(pending)
        } else {
          upstreamDone = true
          if (!finished) {
            head.securedFinish(null)
            finished = true
            drainSinkInto(pending)
          }
        }
      }
      if (from >= pending.length && upstreamDone && !finished) {
        head.securedFinish(null)
        finished = true
        drainSinkInto(pending)
      }
    }

    private def drainSinkInto(buf: mutable.ArrayBuffer[Row]): Unit = sink.drainTo(buf)

    /** The batch's rows as lines, laid out a column at a time; made on first use. */
    private var laidOut: org.gorpipe.gornew.execution.BatchLines = _

    /**
     * Feeds a batch's rows to old gorpipe from lines laid out a column at a time, the whole
     * batch at once: one pass over each column rather than every column asked about every row.
     * False, having fed nothing, for a batch that already keeps its rows as lines — each of those
     * is the row's text as it is — or one with a column that cannot be laid out so.
     */
    private def feedLaidOut(b: RecordBatch): Boolean = {
      if (b.rowCount() == 0) return true
      val n = if (layout == null) inSchema.size() else layout.length
      if (wholeLine && OldAnalysisAdapter.lineOf(b, 0, n) != null) return false
      val cols = new Array[ColumnVector](n)
      var c = 0
      while (c < n) {
        val from = if (layout == null) c else layout(c)
        cols(c) = if (from >= 0) b.column(from) else null
        c += 1
      }
      if (laidOut == null) {
        laidOut = new org.gorpipe.gornew.execution.BatchLines(
          model.kernel(classOf[org.gorpipe.gornew.api.kernels.RenderKernel])
            .orElseGet(() => org.gorpipe.gornew.api.kernels.Kernels.genericRender()))
      }
      if (!laidOut.lay(cols, b.rowCount(), if (nor) OldAnalysisAdapter.NorPrefix else null)) return false
      val bytes = laidOut.bytes()
      var r = 0
      while (r < b.rowCount() && !head.wantsNoMore) {
        val from = laidOut.rowStart(r)
        head.process(new RowBase(new String(bytes, from, laidOut.rowEnd(r) - from,
          java.nio.charset.StandardCharsets.UTF_8)))
        r += 1
      }
      true
    }
  }

  /**
   * Whether a row's own line can go to old gorpipe as it is: the command sees every column of
   * the input, in the input's order. A line-model batch then already holds the row's text.
   */
  private val wholeLine: Boolean = !nor && (layout == null || OldAnalysisAdapter.isIdentity(layout))

  /** One row as old gorpipe text, laid out to the header the command was described with. */
  private def toOldRow(batch: RecordBatch, r: Int, inSchema: Schema, sb: java.lang.StringBuilder,
                       out: RowBytes): Row = {
    if (wholeLine) {
      val line = OldAnalysisAdapter.lineOf(batch, r, if (layout == null) inSchema.size() else layout.length)
      if (line != null) return new RowBase(line)
    }
    // The row's cells as bytes, side by side, decoded once: a column holding text hands its
    // bytes over as they are, where appending it to a builder went a character at a time.
    var at = 0
    // Old gorpipe takes a NOR row behind two placeholder columns.
    if (nor) at = out.putText("chrN\t0\t", at)
    val n = if (layout == null) inSchema.size() else layout.length
    var c = 0
    while (c < n) {
      if (c > 0) {
        out.ensure(at + 1)
        out.bytes(at) = '\t'
        at += 1
      }
      val from = if (layout == null) c else layout(c)
      if (from >= 0) {
        val v = batch.column(from)
        if (!v.isNull(r)) {
          if (v.holdsText()) {
            out.ensure(at + v.byteLength(r))
            at += v.copyBytes(r, out.bytes, at)
          } else {
            sb.setLength(0)
            v.appendTo(sb, r)
            at = out.putText(sb, at)
          }
        }
      }
      c += 1
    }
    new RowBase(new String(out.bytes, 0, at, java.nio.charset.StandardCharsets.UTF_8))
  }

  /**
   * Rows `from` until `to` of the ones old gorpipe emitted, as a batch of the query's row model.
   *
   * Each cell goes in as the text old gorpipe wrote, and the model keeps that text for a column
   * it types as a number — so a decimal spelled 1.00 is written back as 1.00, as old gorpipe
   * would, and an empty cell stays empty. A row old gorpipe keeps as one line of text hands its
   * other cells over as slices of that line, without a String for each.
   */
  private def buildBatch(rows: mutable.ArrayBuffer[Row], from: Int, to: Int, schema: Schema,
                         model: RowModel, out: RowBytes): RecordBatch = {
    val n = to - from
    val ncols = schema.size()
    // A NOR row has the two placeholder columns in front.
    val skip = if (nor) 2 else 0
    val builder = model.newBuilder(schema, n)
    try {
      var i = 0
      while (i < n) {
        rows(from + i) match {
          case row: RowBase if !nor && OldAnalysisAdapter.appendWhole(builder, i, row, ncols, out) =>
            // Taken as one line.
          case row: RowBase =>
            val text = row.getAllCols
            var col = 0
            // Chrom and Pos are taken from the row itself: a command may move a row (PILEUP sets
            // its pos), and the line is not rewritten when it does.
            if (!nor && ncols >= 2) {
              builder.setFromText(0, i, row.chr)
              builder.setFromText(1, i, Integer.toString(row.pos))
              col = 2
            }
            while (col < ncols) {
              val c = col + skip
              val start = if (c == 0) 0 else row.sa(c - 1) + 1
              builder.setFromText(col, i, text, start, row.sa(c))
              col += 1
            }
          case row =>
            var col = 0
            while (col < ncols) {
              val cell: CharSequence =
                if (nor) row.colAsString(col + 2)
                else if (col == 0) row.chr else if (col == 1) Integer.toString(row.pos) else row.colAsString(col)
              builder.setFromText(col, i, if (cell == null) "" else cell.toString)
              col += 1
            }
        }
        i += 1
      }
      builder.build(n)
    } finally {
      builder.close()
    }
  }
}

object OldAnalysisAdapter {

  /** What old gorpipe takes a NOR row behind: two placeholder columns. */
  private[scalabridge] val NorPrefix: Array[Byte] = "chrN\t0\t".getBytes(java.nio.charset.StandardCharsets.UTF_8)

  /**
   * Hands an output row to the builder as one line, when the line is the row exactly: as many
   * cells as the schema, ASCII, and Chrom and Pos spelled as the row has them — a command may
   * move a row (PILEUP sets its pos) without rewriting its line. False, having written nothing,
   * otherwise, and the row is written a cell at a time.
   */
  private[scalabridge] def appendWhole(builder: RowModel.BatchBuilder, i: Int, row: RowBase, ncols: Int,
                                       out: RowBytes): Boolean = {
    if (ncols < 2 || row.numCols() != ncols) return false
    val text = row.getAllCols
    val sa = row.getSplitArray
    val len = text.length()
    if (sa(ncols - 1) != len) return false
    val chr = row.chr
    if (sa(0) != chr.length) return false
    out.ensure(len)
    val bytes = out.bytes
    var k = 0
    while (k < len) {
      val ch = text.charAt(k)
      if (ch > 0x7f) return false
      bytes(k) = ch.toByte
      k += 1
    }
    k = 0
    while (k < sa(0)) {
      if (bytes(k) != chr.charAt(k)) return false
      k += 1
    }
    // Pos as Integer.toString(row.pos) spells it: digits, no sign, no leading zero.
    val posFrom = sa(0) + 1
    val posTo = sa(1)
    if (posTo <= posFrom || row.pos < 0 || (posTo - posFrom > 1 && bytes(posFrom) == '0')) return false
    var value = 0L
    k = posFrom
    while (k < posTo) {
      val d = bytes(k) - '0'
      if (d < 0 || d > 9 || k - posFrom > 10) return false
      value = value * 10 + d
      k += 1
    }
    if (value != row.pos) return false
    if (out.ends.length < ncols) out.ends = new Array[Int](ncols)
    System.arraycopy(sa, 0, out.ends, 0, ncols)
    builder.appendLine(i, bytes, 0, out.ends, 0)
  }

  /** The header the command sees: the one it was described with, typed from the input. */
  def rowHeaderOf(schema: Schema, oldHeader: util.List[String], layout: Array[Int],
                  nor: Boolean): RowHeader = {
    val n = if (layout == null) schema.size() else layout.length
    val names = new Array[String](n)
    val types = new Array[String](n)
    var i = 0
    while (i < n) {
      val from = if (layout == null) i else layout(i)
      names(i) = if (layout == null) schema.field(i).name() else oldHeader.get(i)
      types(i) = if (from < 0) "S" else schema.field(from).`type`() match {
        case DataType.INT => "I"
        case DataType.LONG => "L"
        case DataType.DOUBLE => "D"
        case DataType.BOOLEAN => "B"
        case _ => "S"
      }
      i += 1
    }
    if (nor) RowHeader(Array("ChromNOR", "PosNOR") ++ names, Array("S", "I") ++ types)
    else RowHeader(names, types)
  }

  /** Whether `layout` takes every column from where it already is. */
  def isIdentity(layout: Array[Int]): Boolean = {
    var i = 0
    while (i < layout.length) {
      if (layout(i) != i) return false
      i += 1
    }
    true
  }

  /**
   * Row `r` as the line the batch already holds, or null when it holds none.
   *
   * A line-model batch keeps each row's cells next to each other, tabs between, as one span of
   * bytes; decoding that span is the row's text, made once rather than cell by cell. Anything
   * else — another model, or a batch whose columns are not all of that line — has no line.
   */
  def lineOf(batch: RecordBatch, r: Int, width: Int): String = batch match {
    case b: org.gorpipe.gornew.line.LineRecordBatch if b.schema().size() == width =>
      val from = b.rowStart(r)
      new String(b.block(), from, b.rowEnd(r) - from, java.nio.charset.StandardCharsets.UTF_8)
    // A heap batch read from text that nothing has rewritten keeps its lines too.
    case h: org.gorpipe.gornew.api.HeapRecordBatch if h.hasLines() && h.schema().size() == width && width > 0 =>
      val from = h.rowStarts()(r)
      new String(h.lines(), from, h.cellEnd(width - 1, r) - from, java.nio.charset.StandardCharsets.UTF_8)
    case _ => null
  }

  /** As the batch size: the one of the query, asked for when it runs. */
  val QueryBatchSize = 0

  /** How many first rows old gorpipe infers types from, ahead of a command that needs them. */
  val SampleRows: Int = System.getProperty("gor.gorfiltering.max_rows_buffered", "10000").toInt

  /**
   * The header a command is set up with, `base`, with the types of the `infer` columns — given
   * as positions in the described header — worked out as old gorpipe works them out: by the same
   * code, from the same first rows.
   *
   * Old gorpipe infers the types of every column whose type is not known ahead of a command that
   * needs types, such as CALC; a column gornew only assumes to be text, as one made by an old
   * command or read from a file with no types line, is given the type old gorpipe would infer,
   * so a CALC column of numbers is still a number to the CALC after it. The rows read for this
   * are put back in front of the input.
   */
  def typedHeader(base: RowHeader, in: Ahead, layout: Array[Int], nor: Boolean,
                  infer: Array[Int]): RowHeader = {
    if (infer.isEmpty) return base
    val shift = if (nor) 2 else 0
    val line = new java.lang.StringBuilder()
    val sample = in.sample(SampleRows, (b, r) => {
      line.setLength(0)
      if (nor) line.append("chrN\t0")
      var k = 0
      while (k < layout.length) {
        if (k > 0 || nor) line.append('\t')
        if (layout(k) >= 0) {
          val v = b.column(layout(k))
          if (!v.isNull(r)) v.appendTo(line, r)
        }
        k += 1
      }
      new RowBase(line.toString)
    })
    if (sample.isEmpty) return base
    val inferral = gorsat.Analysis.InferColumnTypes()
    inferral.setRowHeader(base)
    inferral.colsToSet = infer.map(_ + shift)
    inferral.analyzeColumnTypes(sample.toArray, sample.length)
    if (inferral.columnTypes == null || inferral.columnTypes.length != base.columnNames.length) base
    else RowHeader(base.columnNames, inferral.columnTypes)
  }

  /** An input, with the batches read for a sample of its rows put back in front of it. */
  final class Ahead(in: CloseableBatchIterator) extends CloseableBatchIterator {
    private val read = new util.ArrayDeque[RecordBatch]()

    /** Up to `rows` of the first rows, each as `rowOf` makes it from its batch and position. */
    def sample(rows: Int, rowOf: (RecordBatch, Int) => Row): Array[Row] = {
      val out = mutable.ArrayBuffer[Row]()
      while (out.length < rows && in.hasNext) {
        val b = in.next()
        read.add(b)
        var r = 0
        while (r < b.rowCount() && out.length < rows) {
          out += rowOf(b, r)
          r += 1
        }
      }
      out.toArray
    }

    override def hasNext: Boolean = !read.isEmpty || in.hasNext

    override def next(): RecordBatch = if (!read.isEmpty) read.poll() else in.next()

    override def close(): Unit = {
      while (!read.isEmpty) read.poll().close()
      in.close()
    }
  }

  /**
   * Where each column of `described` is in `input`: its position, or -1 when the column is no
   * longer there. Names match exactly, each input column used once.
   */
  def layout(described: util.List[String], input: Schema): Array[Int] = {
    val taken = new Array[Boolean](input.size())
    val out = new Array[Int](described.size())
    var k = 0
    while (k < described.size()) {
      var j = 0
      while (j < input.size() && (taken(j) || input.field(j).name() != described.get(k))) j += 1
      if (j < input.size()) { taken(j) = true; out(k) = j } else out(k) = -1
      k += 1
    }
    out
  }
}

/** Trailing Analysis that captures everything fed to it. */
final class SinkAnalysis extends Analysis {
  private val captured = new mutable.ArrayBuffer[Row]()

  override def process(r: Row): Unit = {
    captured += r
  }

  override def finish(): Unit = {}

  /** How many rows have been captured and not yet taken. */
  def size: Int = captured.length

  /** The `i`-th captured row. */
  def apply(i: Int): Row = captured(i)

  /** Lets go of what was captured. */
  def clear(): Unit = captured.clear()

  /** Moves everything captured so far onto the end of `buf`. */
  def drainTo(buf: mutable.ArrayBuffer[Row]): Unit = {
    if (captured.nonEmpty) {
      buf ++= captured
      captured.clear()
    }
  }

  def takeAll(): Seq[Row] = {
    if (captured.isEmpty) return Nil
    val out = captured.toList
    captured.clear()
    out
  }
}

/** Suppress unused-symbol warnings for PhysicalExpr import (kept for callers extending the file). */
@SuppressWarnings(Array("ScalaUnusedSymbol"))
private object Unused {
  val _ignore: PhysicalExpr = null
}

/** A growable byte array one row's text is gathered in, owned by one iterator. */
private[scalabridge] final class RowBytes {
  var bytes = new Array[Byte](256)
  /** Cell ends for a whole line handed to a builder. */
  var ends = new Array[Int](16)

  def ensure(len: Int): Unit =
    if (len > bytes.length) bytes = java.util.Arrays.copyOf(bytes, math.max(len, bytes.length * 2))

  /** Appends text as UTF-8 at `at`, returning where it ends. */
  def putText(text: CharSequence, at: Int): Int = {
    ensure(at + org.gorpipe.gornew.api.Utf8Bytes.maxEncodedLength(text.length()))
    at + org.gorpipe.gornew.api.Utf8Bytes.encode(text, 0, text.length(), bytes, at)
  }
}
