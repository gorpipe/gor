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
 *  - Captured rows are repackaged into `RecordBatch`es of `outBatchSize` and yielded downstream.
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
    outBatchSize: Int = 1024
) extends PhysicalPlan {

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
    head.setRowHeader(rowHeaderOf(inSchema))
    head.securedSetup(null)

    val inner = input.execute(ctx)
    new BridgeIterator(inner, head, sink, inSchema)
  }

  private def rowHeaderOf(schema: Schema): RowHeader = {
    val names = new Array[String](schema.size())
    val types = new Array[String](schema.size())
    var i = 0
    while (i < schema.size()) {
      names(i) = schema.field(i).name()
      types(i) = schema.field(i).`type`() match {
        case DataType.INT => "I"
        case DataType.LONG => "L"
        case DataType.DOUBLE => "D"
        case DataType.BOOLEAN => "B"
        case _ => "S"
      }
      i += 1
    }
    RowHeader(names, types)
  }

  private final class BridgeIterator(
      inner: CloseableBatchIterator,
      head: Analysis,
      sink: SinkAnalysis,
      inSchema: Schema
  ) extends CloseableBatchIterator {

    private val pending = new mutable.ArrayBuffer[Row]()
    private var upstreamDone = false
    private var finished = false
    private var closed = false

    override def hasNext: Boolean = {
      if (closed) return false
      ensurePending()
      pending.nonEmpty
    }

    override def next(): RecordBatch = {
      if (!hasNext) throw new NoSuchElementException
      val take = math.min(outBatchSize, pending.length)
      val slice = pending.take(take).toList
      pending.remove(0, take)
      val batch = buildBatch(slice, outputSchema)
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
      while (pending.length < outBatchSize && !upstreamDone) {
        if (inner.hasNext) {
          val b = inner.next()
          // The rows are copied out as text, so the batch is done with once they are fed in;
          // under the Arrow model it holds memory that has to be given back.
          try {
            var r = 0
            while (r < b.rowCount()) {
              head.process(toOldRow(b, r, inSchema))
              r += 1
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
      if (pending.isEmpty && upstreamDone && !finished) {
        head.securedFinish(null)
        finished = true
        drainSinkInto(pending)
      }
    }

    private def drainSinkInto(buf: mutable.ArrayBuffer[Row]): Unit = {
      val captured = sink.takeAll()
      if (captured.nonEmpty) buf ++= captured
    }
  }

  private def toOldRow(batch: RecordBatch, r: Int, inSchema: Schema): Row = {
    val sb = new java.lang.StringBuilder()
    var c = 0
    val ncols = inSchema.size()
    while (c < ncols) {
      if (c > 0) sb.append('\t')
      val v = batch.column(c)
      if (!v.isNull(r)) sb.append(v.getString(r))
      c += 1
    }
    new RowBase(sb.toString)
  }

  private def buildBatch(rows: List[Row], schema: Schema): RecordBatch = {
    val n = rows.length
    val ncols = schema.size()
    val cols = new util.ArrayList[ColumnVector](ncols)
    val nulls = Array.fill(ncols)(new NullBitmap(n))
    val strBuilders = Array.fill(ncols)(if (schema.field(0) != null) new Array[String](n) else null)

    val builders: Array[AnyRef] = new Array[AnyRef](ncols)
    var c = 0
    while (c < ncols) {
      builders(c) = schema.field(c).`type`() match {
        case DataType.STRING => new Array[String](n)
        case DataType.INT => new Array[Int](n)
        case DataType.LONG | DataType.DOUBLE => new Array[Double](n)
        case DataType.BOOLEAN => new Array[Boolean](n)
      }
      c += 1
    }

    var i = 0
    rows.foreach { row =>
      var col = 0
      while (col < ncols) {
        val text: CharSequence = if (col == 0) row.chr else if (col == 1) Integer.toString(row.pos) else row.colAsString(col)
        val s = if (text == null) "" else text.toString
        if (s.isEmpty) {
          nulls(col).setNull(i)
        } else {
          schema.field(col).`type`() match {
            case DataType.STRING => builders(col).asInstanceOf[Array[String]](i) = s
            case DataType.INT => builders(col).asInstanceOf[Array[Int]](i) = s.toInt
            case DataType.LONG | DataType.DOUBLE => builders(col).asInstanceOf[Array[Double]](i) = s.toDouble
            case DataType.BOOLEAN => builders(col).asInstanceOf[Array[Boolean]](i) = s.toBoolean
          }
        }
        col += 1
      }
      i += 1
    }

    c = 0
    while (c < ncols) {
      cols.add(schema.field(c).`type`() match {
        case DataType.STRING => new StringColumn(builders(c).asInstanceOf[Array[String]], nulls(c))
        case DataType.INT => new IntColumn(builders(c).asInstanceOf[Array[Int]], nulls(c))
        case DataType.LONG | DataType.DOUBLE => new DoubleColumn(builders(c).asInstanceOf[Array[Double]], nulls(c))
        case DataType.BOOLEAN => new BooleanColumn(builders(c).asInstanceOf[Array[Boolean]], nulls(c))
      })
      c += 1
    }
    RecordBatch.of(schema, cols, n)
  }
}

/** Trailing Analysis that captures everything fed to it. */
final class SinkAnalysis extends Analysis {
  private val captured = new mutable.ArrayBuffer[Row]()

  override def process(r: Row): Unit = {
    captured += r
  }

  override def finish(): Unit = {}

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
