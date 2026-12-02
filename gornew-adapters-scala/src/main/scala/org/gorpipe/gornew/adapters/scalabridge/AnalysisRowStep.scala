package org.gorpipe.gornew.adapters.scalabridge

import gorsat.Commands.{Analysis, RowHeader}
import org.gorpipe.gor.model.Row
import org.gorpipe.gornew.physical.RowViewExec

import java.util

/**
 * An old gorpipe command, as a [[RowViewExec.RowStep]]: rows go in through its own `process`,
 * and whatever it passes on is caught at the end of the pipe.
 *
 * The command is set up against the header it was built for — the columns the step reads and the
 * row id, with their types — since old commands such as WHERE compile their expressions against
 * those types before the first row arrives.
 */
final class AnalysisRowStep(analysis: Analysis, header: RowHeader) extends RowViewExec.RowStep {

  private val sink = new SinkAnalysis()
  analysis | sink
  analysis.setRowHeader(header)
  analysis.securedSetup(null)
  private var finished = false

  override def process(row: Row): Unit = analysis.process(row)

  override def wantsNoMore(): Boolean = analysis.wantsNoMore

  override def finish(): Unit = {
    if (!finished) {
      finished = true
      analysis.securedFinish(null)
    }
  }

  override def drain(): util.List[Row] = {
    val rows = sink.takeAll()
    val out = new util.ArrayList[Row](rows.size)
    rows.foreach(out.add)
    out
  }

  /** Finishing is also how an old command lets go of what it holds, such as SORT's spill files. */
  override def close(): Unit = finish()
}
