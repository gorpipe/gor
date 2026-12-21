/*
 *  BEGIN_COPYRIGHT
 *
 *  Copyright (C) 2011-2013 deCODE genetics Inc.
 *  Copyright (C) 2013-2019 WuXi NextCode Inc.
 *  All Rights Reserved.
 *
 *  GORpipe is free software: you can redistribute it and/or modify
 *  it under the terms of the AFFERO GNU General Public License as published by
 *  the Free Software Foundation.
 *
 *  GORpipe is distributed "AS-IS" AND WITHOUT ANY WARRANTY OF ANY KIND,
 *  INCLUDING ANY IMPLIED WARRANTY OF MERCHANTABILITY,
 *  NON-INFRINGEMENT, OR FITNESS FOR A PARTICULAR PURPOSE. See
 *  the AFFERO GNU General Public License for the complete license terms.
 *
 *  You should have received a copy of the AFFERO GNU General Public License
 *  along with GORpipe.  If not, see <http://www.gnu.org/licenses/agpl-3.0.html>
 *
 *  END_COPYRIGHT
 */

// gorsatDynIterator.scala
// (c) deCODE genetics
// 18th June, 2012, Hakon Gudbjartsson

package gorsat

import org.gorpipe.base.logging.LogRedaction
import gorsat.Commands.{CommandArguments, CommandParseUtilities}
import org.gorpipe.exceptions.{GorDataException, GorParsingException, GorSystemException}
import org.gorpipe.gor.function.FunctionSources
import org.gorpipe.gor.model.{GenomicIterator, Row}
import org.gorpipe.gor.session.{GorContext, GorSession}
import org.gorpipe.gor.util.{DataUtil, Util}
import org.gorpipe.model.gor.iterators.{LineIterator, TimedRowSource}
import org.gorpipe.model.gor.{Pipes, RowObj}
import org.gorpipe.util.Pair
import org.slf4j.LoggerFactory

import java.util.Objects

object DynIterator {
import gorsatGorIterator._

val numNonArgs = 1
// Max nesting of yml reports that render other yml reports in a dynamic source
val MAX_YML_EXPANSION_DEPTH = 32

/**
  * Positions in a source step of the first nested source, <(query) or a function source such as report(file.yml),
  * and of the first yml report source, e.g. file.yml, file.yml(args) or file.yml::Report. Each is the length of the
  * step if there is none. Positions are those of whole tokens, a path that merely contains ".yml" (e.g. the bucketize
  * temp table x.YMLY9IF6.gord) or a token whose text appears earlier inside another token is not mistaken for a source.
  */
case class SourceIndexes(nested: Int, yml: Int)

def sourceIndexes(step : String) : SourceIndexes = {
  var nested = step.length
  var yml = step.length
  var from = 0
  for (token <- CommandParseUtilities.quoteSafeSplit(step, ' ')) {
    // Tokens come in order, so search from the end of the previous one to get this token's own position
    val pos = step.indexOf(token, from)
    if (pos >= 0) {
      from = pos + token.length
      val t = token.trim
      if (t.nonEmpty) {
        if (nested == step.length && (t.startsWith("<(") || FunctionSources.isFunctionSource(t))) nested = pos
        if (yml == step.length && DataUtil.isYml(t)) yml = pos
      }
    }
  }
  SourceIndexes(nested, yml)
}

var createGorIterator : GorContext => gorsatGorIterator = _

def addStartSelector(cmd : String, seekChr : String, seekPos : Int, endPos : Int, seekOnly : Boolean, bufsize : Int, isHeader : Boolean, session : GorSession) : String = {
    val allowedCmds = session.getSystemContext.getCommandWhitelist.asInstanceOf[java.util.Map[String,Any]]
    var end = cmd.indexOf(' ')
    if( end == -1 ) end = cmd.length
    val cmdname = cmd.substring(0,end).toLowerCase

    if (cmd.toLowerCase.startsWith("gorrow ")) return cmd
    else if (cmd.toLowerCase.startsWith("gorrows ")) return cmd
    else if (cmd.toLowerCase.startsWith("nor ")) return cmd
    else if (cmd.toLowerCase.startsWith("norif ")) return cmd
    else if (cmd.toLowerCase.startsWith("norrows ")) return cmd
    else if (cmd.toLowerCase.startsWith("sdl ")) return cmd
    else if (cmd.toLowerCase.startsWith("norsql ")) return cmd
    else if (cmd.toLowerCase.startsWith("meta ")) return cmd
    else if (cmd.toLowerCase.startsWith("exec ")) return cmd
    var cmd2 = cmd

    val lcmd = cmd2.toLowerCase
    var offset = if (lcmd.startsWith("gor ") || lcmd.startsWith("cmd ") || lcmd.startsWith("sql ")) 4
      else if (lcmd.startsWith("gorif ")) 6
      else if (lcmd.startsWith("gorsql ")) 7
      else if (allowedCmds != null && allowedCmds.keySet().stream().map(s => s.toLowerCase).anyMatch(s => s.equals(cmdname.toLowerCase))) cmdname.length + 1
      else -1
    if( isHeader ) {
      if( offset == -1 ) return "gor "+cmd
      else return cmd
    } else if( bufsize != -1 ) {
      val bufstr = "-b "+bufsize
      if( offset > 0 ) cmd2 = cmd2.slice(0,offset) + bufstr + cmd2.slice(offset-1,cmd2.length)
      else cmd2 = "gor "+bufstr+cmd2
      offset += bufstr.length+1
    }

    if (!seekOnly /* && !(cmd2.toLowerCase.contains("-pchr") || cmd2.toLowerCase.contains("-p chr")) */ ) {
      if( offset != -1 ) cmd2 = cmd2.slice(0,offset)+"-p #chrGOR#:#startGOR#-"+(if (endPos == -1) " " else "#endGOR# ")+cmd2.slice(offset,cmd2.length)
      else cmd2 = "gor -p #chrGOR#:#startGOR#-"+(if (endPos == -1) " " else "#endGOR# ")+cmd2
    }
    if (seekOnly) {
      if ( offset != -1 ) cmd2 = cmd2.slice(0,offset)+"-seek #chrGOR#:#startGOR# "+cmd2.slice(offset,cmd2.length)
      else cmd2 = "gor -seek #chrGOR#:#startGOR# "+cmd2
    }
    val ret = cmd2.replace("""#chrGOR#""",seekChr).replace("""#startGOR#""",seekPos.toString).replace("#endGOR#",""+endPos.toString)
    ret
}

class DynamicRowSource(iteratorCommand : String, context: GorContext, fixHeader : Boolean = true) extends TimedRowSource {
  private val logger = LoggerFactory.getLogger(this.getClass)

  protected var itDyn : gorsatGorIterator = _
  protected var seekedChr = ""
  protected var seekedPos = 0

  var avgSeekTimeMillis : Double = 0.0
  var usedFiles : List[String] = Nil
  val drsGorPipeSession: GorSession = context.getSession
  val maxCommandSize = 100000
  var nor = false
  val NO_QUERY_RECONSTRUCTION = java.lang.Boolean.parseBoolean(Objects.requireNonNullElse(System.getenv("GOR_NO_QUERY_RECONSTRUCTION"),"false"))

  override def getAvgSeekTimeMilliSecond: Double = avgSeekTimeMillis

  override def getAvgBasesPerMilliSecond: Double = theSource.getAvgBasesPerMilliSecond
  override def getAvgRowsPerMilliSecond: Double = theSource.getAvgRowsPerMilliSecond
  override def getAvgBatchSize: Double = theSource.getAvgBatchSize

  override def getCurrentBatchSize: Int = theSource.getCurrentBatchSize
  override def getCurrentBatchLoc: Int = theSource.getCurrentBatchLoc
  override def getCurrentBatchRow(i : Int): Row = theSource.getCurrentBatchRow(i)

  def isNor: Boolean = {
    nor
  }

  def hasNext2 : Boolean = {
    if (!mustReCheck) return myHasNext
    mustReCheck = false
    while (theSource.hasNext) {
      val r = theSource.next()
       if (r.chr >= seekedChr && r.pos >= seekedPos) {
        myNext = r
        myHasNext = true
        return true
      }
    }
    myHasNext = false
    false
  }

  override def openSource(seekChr: String, seekPos: Int, endPos: Int): Unit = {
    if (NO_QUERY_RECONSTRUCTION && seekChr!=null && theSource!=null) {
      theSource.seek(seekChr, seekPos, endPos)
    } else {
      close()
      itDyn = createGorIterator(context)
      itDyn.fixHeader = fixHeader
      val cmd = if (seekChr != null) modifiedCommand(iteratorCommand, seekChr, seekPos, endPos, seekOnly = false) else iteratorCommand
      itDyn.scalaInit(cmd)
      usedFiles = itDyn.getUsedFiles
      theSource = itDyn.getRowSource
    }
  }

  def setRange(seekChr: String, seekPos : Int, endPos : Int): Unit = {
    incStat("setRange")
    openSource(seekChr, seekPos, endPos)
    seekedChr = seekChr
    seekedPos = seekPos
    mustReCheck = true
  }

  override def isBuffered: Boolean = true

  // True if the report builder expanded the step. The report builder drops a leading gor/nor and normalizes whitespace
  // even when there is nothing to expand, so compare the tokens without the input command.
  private def isReportExpanded(step : String, parsed : String) : Boolean = {
    val parsedStep = normalizedStep(parsed)
    parsedStep != normalizedStep(step) && parsedStep != normalizedStep(step.trim, dropInput = true)
  }

  // The step's tokens joined by single spaces, optionally without a leading gor/nor input command
  private def normalizedStep(step : String, dropInput : Boolean = false) : String = {
    val tokens = CommandParseUtilities.quoteSafeSplit(step.trim, ' ').map(_.trim).filter(_.nonEmpty)
    val dropped = if (dropInput && tokens.nonEmpty && Set("GOR", "NOR").contains(tokens(0).toUpperCase)) tokens.drop(1) else tokens
    dropped.mkString(" ")
  }

  /**
    * @param expandedYml yml report steps already expanded on the way here (including through merge right sources),
    *                    to detect reports that render each other
    */
  def modifiedCommand(cmd : String, seekChr: String, seekPos : Int, endPos : Int, seekOnly : Boolean, getHeader : Boolean = false,
                      expandedYml : List[String] = Nil) : String = {
    var header = getHeader
    val creates = CommandParseUtilities.quoteSafeSplit(cmd,';').map( _.trim )
    val prefix = creates.slice(0,creates.length-1).mkString(";")
    val gorcmd = creates(creates.length-1)
    val pipeSteps = CommandParseUtilities.quoteSafeSplit(gorcmd,'|').map( _.trim )
    var i = 0
    val buffsize = if(getBufferSize == Pipes.rowsToProcessBuffer ) -1 else getBufferSize
    while (i < pipeSteps.length) {
      if (i == 0) {
        val idx = sourceIndexes(pipeSteps(0))
        val reportBuilder = drsGorPipeSession.getSystemContext.getReportBuilder
        val parsed = if ((idx.yml < idx.nested) && reportBuilder != null) reportBuilder.parse(pipeSteps(0)) else null
        // Only recurse when the report builder expanded something, otherwise we would recurse forever
        if (parsed != null && isReportExpanded(pipeSteps(0), parsed)) {
          val step = normalizedStep(pipeSteps(0))
          if (expandedYml.contains(step) || expandedYml.length >= MAX_YML_EXPANSION_DEPTH) {
            throw new GorParsingException("Cyclic or too deeply nested yml reports: " + (step :: expandedYml).reverse.mkString(" -> "))
          }
          pipeSteps(0) = modifiedCommand(parsed, seekChr, seekPos, endPos, seekOnly, header, step :: expandedYml)
          header = false
        } else pipeSteps(0) = addStartSelector(pipeSteps(0),seekChr,seekPos,endPos,seekOnly,buffsize,header,context.getSession)
      } else if (pipeSteps(i).toUpperCase.startsWith("MERGE")) {
        val args = CommandParseUtilities.quoteSafeSplitAndTrim(pipeSteps(i),' ')
        val (inputArguments, _) = CommandParseUtilities.validateCommandArguments(args, CommandArguments("-u -s -i","-e",numNonArgs))
        val rightFile = inputArguments(1).trim
        if (FunctionSources.isFunctionSource(rightFile)) {
          val mergeCommand = CommandParseUtilities.parseNestedCommand(rightFile, context.getSession)
          pipeSteps(i) = pipeSteps(i).replace(rightFile,"<("+modifiedCommand(mergeCommand,seekChr,seekPos,endPos,seekOnly,expandedYml = expandedYml)+")")
        } else if (CommandParseUtilities.isNestedCommand(rightFile)) {
          val mergeCommand = CommandParseUtilities.parseNestedCommandUntrimmed(rightFile)
          pipeSteps(i) = pipeSteps(i).replace("<("+mergeCommand+")","<("+modifiedCommand(mergeCommand,seekChr,seekPos,endPos,seekOnly,expandedYml = expandedYml)+")")
        } else {
          val mergeCommand = rightFile
          pipeSteps(i) = pipeSteps(i).replace(mergeCommand,"<("+addStartSelector(mergeCommand,seekChr,seekPos,endPos,seekOnly,buffsize,header,context.getSession)+")")
        }
      }
      i += 1
    }
    (if (prefix.nonEmpty) prefix+";" else "") + (
      if (header) {
        pipeSteps.map(s => {
          if (s.toLowerCase.contains("sdl")) {
            s
          } else if (s.toLowerCase.startsWith("write ")) {
            // Skip write commands when getting header
            "skip -1"
          } else {
            CommandParseUtilities.quoteSafeReplace(s,"|","| top 0 |")
          }
        }).mkString("| top 0 |")+"| top 0"
      } else {
        pipeSteps.mkString("|")
      })
  }

  def setPositionWithoutChrLimits(seekChr: String, seekPos : Int): Unit = {
    close()
    itDyn = createGorIterator(context)
    itDyn.fixHeader = fixHeader
    itDyn.scalaInit(modifiedCommand(iteratorCommand,seekChr,seekPos,-1,seekOnly = true))
    usedFiles = itDyn.getUsedFiles
    theSource = itDyn.getRowSource
    seekedChr = seekChr
    seekedPos = seekPos
    mustReCheck = true
  }

  def close() : Unit = {
    if (itDyn != null) itDyn.close() // calls theSource.close
  }

  def getContextHeader(norContext : Boolean) : String = {
    var header = super.getHeader
    if (header != "") return header
    val itCmd = Util.removeSeekFilterOptionsFromQuery(iteratorCommand.replace("| top 0 ", ""))

    drsGorPipeSession.getCache.getHeaderFileMap.putIfAbsent(itCmd, new Pair[String, Array[String]]())

    val headerFiles = drsGorPipeSession.getCache.getHeaderFileMap.get(itCmd)

    headerFiles.synchronized {
      if( headerFiles.getFormer != null ) {
        header = headerFiles.getFormer
        setHeader(header)
        usedFiles = headerFiles.getLatter.toList
        logger.debug(s"Header cache hit: ${LogRedaction.scrub(itCmd)} -> $header")
      } else {
        logger.debug(s"Header cache miss: ${LogRedaction.scrub(itCmd)}")

        var headerItDyn: gorsatGorIterator = null
        headerItDyn = createGorIterator(context.createNestedContext(null, null, "getHeader"))
        headerItDyn.fixHeader = fixHeader
        val mcmd = if (norContext) {
          iteratorCommand
        } else {
          var iteratorCommand2 = iteratorCommand
          if (iteratorCommand2.contains(" -seek ")) {
            val largs = CommandParseUtilities.quoteSafeSplit(iteratorCommand2, ' ')
            val chrpos = CommandParseUtilities.stringValueOfOption(largs, "-seek")
            iteratorCommand2 = iteratorCommand2.replace("-seek " + chrpos, "")
          }
          modifiedCommand(iteratorCommand2, "chr1", 0, -1, seekOnly = false, getHeader = true)
        }
        headerItDyn.scalaInit(mcmd)
        nor = headerItDyn.isNorContext
        header = headerItDyn.getHeader
        headerFiles.setFormer(header)
        headerFiles.setLatter(headerItDyn.getUsedFiles.toArray)

        headerItDyn.close()
        setHeader(header)
        usedFiles = headerFiles.getLatter.toList
      }
    }
    header
  }

  override def getHeader : String = {
    getContextHeader(false)
  }

  def getLineHeader : String = {
    getHeader
  }
}

  class DynamicNorSource(iteratorCommand : String, context: GorContext) extends DynamicRowSource(iteratorCommand, context) with LineIterator {
    override def nextLine : String = { super.next().otherCols }
    override def getHeader : String = {
      getContextHeader(true)
    }
    override def getLineHeader : String = {
      val rawHeader = super.getHeader
      val firstTabIndex = rawHeader.indexOf('\t')
      val secondTabIndex = rawHeader.indexOf('\t', firstTabIndex + 1)
      rawHeader.substring(secondTabIndex + 1)
    }
    def getIterator: Iterator[String] = {
      val dns = this
      new Iterator[String] {
        override def hasNext: Boolean = dns.hasNext
        override def next(): String = dns.nextLine
      }
    }
  }

  class DynamicNorGorSource(iteratorCommand : String, context: GorContext) extends DynamicRowSource(iteratorCommand, context) {
    override def next() : Row = { val x = super.next(); RowObj("chr1",0,x.toString) }
    override def getHeader : String = { "ChromNOR\tPosNOR\t"+super.getHeader }

  }

  class DynamicGorNorSource(iteratorCommand : String, context: GorContext) extends DynamicRowSource(iteratorCommand, context) {
    override def next() : Row = {
      val nr = super.next()
      try {
        val chrom = nr.colAsString(2).toString
        val pos = nr.colAsInt(3)
        val rest = nr.colsSlice(4, nr.numCols()).toString
        val r = RowObj.apply(chrom, pos, rest)
        r
      } catch {
        case e: ArrayIndexOutOfBoundsException =>
          val exception = new GorDataException("Invalid GOR row", nr.otherCols())
          throw exception
      }
    }

    override def getHeader : String = {
      val h = super.getHeader
      h.substring(h.indexOf('\t',h.indexOf('\t')+1)+1)
    }
  }
}
