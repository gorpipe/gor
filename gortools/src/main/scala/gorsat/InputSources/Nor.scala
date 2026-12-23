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

package gorsat.InputSources

import gorsat.Commands.CommandParseUtilities.{hasOption, stringValueOfOption}
import gorsat.Commands.{CommandArguments, CommandParseUtilities, InputSourceInfo, InputSourceParsingResult}
import gorsat.DynIterator
import gorsat.DynIterator.{DynamicNorGorSource, DynamicNorSource}
import gorsat.Iterators.{NoValidateNorInputSource, NorInputSource, ServerGorSource, ServerNorGorSource}
import gorsat.Utilities.{AnalysisUtilities, Utilities}
import gorsat.process.{NordIterator, PipeOptions}
import org.gorpipe.gor.driver.meta.{DataType, DictionaryOptions, DictionarySourceReference}
import org.gorpipe.gor.model.{DefaultChromoLookup, FileReader, GenomicIterator, GorOptions, SourceRef}
import org.gorpipe.gor.session.GorContext
import org.gorpipe.gor.table.NorDictionaryTable
import org.gorpipe.gor.table.dictionary.DictionaryTableMeta
import org.gorpipe.gor.table.dictionary.gor.GorDictionaryTableMeta
import org.gorpipe.gor.table.dictionary.nor.NorDictionaryTableMeta
import org.gorpipe.gor.util.DataUtil

import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters._

object Nor
{
  private val norOptions: List[String] = List("-h", "-asdict", "-r", "-i", "-m", "-nl", "-fs", "-nv")
  private val norValueOptions: List[String] = List("-f", "-ff", "-s", "-d", "-c", "-time")
  private val norifValueOptions: List[String] = norValueOptions ::: List("-dh")
  private val gornorOptions: List[String] = norOptions.filter(element => element != "nv")

  def processNorArguments(context: GorContext, argString: String, iargs: Array[String],
                          args: Array[String]): InputSourceParsingResult = {

    val ignoreEmptyLines = hasOption(args, "-i")
    val forceReadHeader = hasOption(args, "-h")
    var maxWalkDepth = 1
    if (hasOption(args, "-r")) {
      maxWalkDepth = CommandParseUtilities.intValueOfOptionWithDefault(args, "-d", Int.MaxValue)
    }
    val hideModificationDate = hasOption(args, "-m")
    val followLinks = !hasOption(args, "-nl")
    val noValidation = hasOption(args, "-nv")

    val inputParams = iargs(0)
    var inputSource: GenomicIterator = null

    if (hasOption(args, "-time")) {
      val queryTime = CommandParseUtilities.epochValueOfOption(args, "-time")
      context.getSession.getProjectContext.getFileReader.setQueryTime(queryTime)
    }

    try {
      val inputUpper = inputParams.toUpperCase
      if (CommandParseUtilities.isNestedCommand(inputParams)) {
        try {
          val iteratorCommand = CommandParseUtilities.parseNestedCommand(inputParams, context.getSession)
          val iteratorCommandUpper = iteratorCommand.toUpperCase

          val iscmd: Boolean = if (iteratorCommandUpper.startsWith("CMD ")) {
            var k = 4
            while (k > 0 && iteratorCommandUpper.charAt(k) == '-') {
              if (iteratorCommandUpper.charAt(k + 1) == 'N') {
                k = -1
              } else {
                k = iteratorCommandUpper.indexOf(' ', k + 1) + 1
              }
            }
            if (k == -1) false else true
          } else false

          if (iteratorCommandUpper.startsWith("GOR") || iteratorCommandUpper.startsWith("GORIF")|| iscmd) {
            inputSource = new DynamicNorGorSource(iteratorCommand, context)
          } else {
            inputSource = new DynamicNorSource(iteratorCommand, context)
          }
        } catch {
          case e: Exception => if (inputSource != null) {
            inputSource.close()
          }
            throw e
        }
      } else if (DataUtil.isYml(inputUpper)) {
        val qr = context.getSession.getSystemContext.getReportBuilder.parse(iargs(0))
        val qra = Array(qr)
        val gorpipe = DynIterator.createGorIterator(context)

        val options = new PipeOptions()
        options.parseOptions(qra)
        gorpipe.processArguments(qra, executeNor = true)

        if (gorpipe.getRowSource != null) {
          inputSource = gorpipe.getRowSource
        }
      } else if (DataUtil.isParquet(inputUpper)) {
        val extraFilterArgs: String = if(hasOption(args, "-fs")) " -fs" else ""
        val sourceColumnArgs: String = if(hasOption(args, "-s")) " -s " + stringValueOfOption(args, "-s") else ""

        if (CommandParseUtilities.hasOption(args, "-c")) {
          val cols = CommandParseUtilities.stringValueOfOption(args, "-c")
          context.setSortCols(cols)
        }

        if (hasOption(args, "-f")) {
          val tags = stringValueOfOption(args, "-f")
          inputSource = new ServerGorSource(inputParams + " -f " + tags + extraFilterArgs + sourceColumnArgs,  context, true)
        } else if (hasOption(args, "-ff")) {
          val tags = stringValueOfOption(args, "-ff")
          inputSource = new ServerGorSource(inputParams + " -ff " + tags + extraFilterArgs + sourceColumnArgs,  context, true)
        } else inputSource = new ServerGorSource(inputParams, context, true)
      } else if (DataUtil.isGor(inputUpper) ||
          DataUtil.isGorz(inputUpper) ||
          (DataUtil.isGord(inputUpper) &&
          !hasOption(args, "-asdict"))) {

        val extraFilterArgs: String = if(hasOption(args, "-fs")) " -fs" else ""
        val sourceColumnArgs: String = if(hasOption(args, "-s")) " -s " + stringValueOfOption(args, "-s") else ""

        if (CommandParseUtilities.hasOption(args, "-c")) {
          val cols = CommandParseUtilities.stringValueOfOption(args, "-c")
          context.setSortCols(cols)
        }

        if (hasOption(args, "-f")) {
          val tags = stringValueOfOption(args, "-f")
          inputSource = new ServerNorGorSource(inputParams + " -f " + tags + extraFilterArgs + sourceColumnArgs,  context, true)
        } else if (hasOption(args, "-ff")) {
          val tags = stringValueOfOption(args, "-ff")
          inputSource = new ServerNorGorSource(inputParams + " -ff " + tags + extraFilterArgs + sourceColumnArgs,  context, true)
        } else if (DataUtil.isGord(inputUpper)) {
          // Without a filter -s only renames the Source column of a dictionary
          inputSource = new ServerNorGorSource(inputParams + sourceColumnArgs, context, true)
        } else inputSource = new ServerNorGorSource(inputParams, context, true)
      } else if (DataUtil.isNord(inputUpper) && !hasOption(args, "-asdict")) {
        inputSource = createNordIterator(inputParams, args, context)
      } else if (iargs.length > 1){
        inputSource = createNordIteratorFromList(iargs, args, context)
      } else {
        if (DataUtil.isNorz(inputUpper)) {
          inputSource = new ServerGorSource(inputParams, context, true)
        } else {
          var inputFile = inputParams
          if (DataUtil.isGord(inputUpper)) {
            var dictPath = Path.of(inputParams)
            val rootPath = context.getSession.getProjectContext.getProjectRootPath
            if (!dictPath.isAbsolute && rootPath != null) {
              dictPath = rootPath.resolve(dictPath)
            }
            if (Files.isDirectory(dictPath)) {
              inputFile = inputParams + "/" + GorOptions.DEFAULT_FOLDER_DICTIONARY_NAME
            }
          }
          val fileReader = context.getSession.getProjectContext.getFileReader
          inputSource = if (noValidation) {
            val dictHeader = if (hasOption(args, "-asdict")) dictionaryHeader(inputFile, fileReader) else null
            new NoValidateNorInputSource(inputFile, fileReader, false, forceReadHeader, maxWalkDepth, followLinks, !hideModificationDate, ignoreEmptyLines, dictHeader)
          } else {
            inputFile = CommandParseUtilities.replaceSingleQuotes(inputFile)
            val dictHeader = if (hasOption(args, "-asdict")) dictionaryHeader(inputFile, fileReader) else null
            new NorInputSource(inputFile, fileReader, false, forceReadHeader, maxWalkDepth, followLinks, !hideModificationDate, ignoreEmptyLines, dictHeader)
          }
        }
      }

      InputSourceParsingResult(inputSource, null, isNorContext = true)
    } catch {
      case e: Exception =>
        if (inputSource != null) inputSource.close()
        throw e
    }
  }

  class Nor() extends InputSourceInfo("NOR", CommandArguments(norOptions.mkString(" "), norValueOptions.mkString(" "), 1), isNorCommand = true) {

    override def processArguments(context: GorContext, argString: String, iargs: Array[String],
                                  args: Array[String]): InputSourceParsingResult = {
      processNorArguments(context, argString, iargs, args)
    }
  }

  class Norif() extends InputSourceInfo("NORIF", CommandArguments(norOptions.mkString(" "), norifValueOptions.mkString(" "), 1), isNorCommand = true) {

    override def processArguments(context: GorContext, argString: String, iargs: Array[String],
                                  args: Array[String]): InputSourceParsingResult = {

      // Filter out filepath if not exists
      val nonExistentFiles = iargs.filter(arg =>
        !CommandParseUtilities.isNestedCommand(arg) &&
          !context.getSession.getProjectContext.getFileReader.existsWithMetaDataUpdate(arg)).toList
      val checkedIargs = iargs.filterNot(nonExistentFiles.contains)

      if (checkedIargs.isEmpty) {
        Utilities.handleNoValidFilePaths(args, isNor = true)
      }else {
        // remove the none existent file paths and -dh (and value) from args
        var updatedArgs = args.filterNot(nonExistentFiles.contains)
        if (hasOption(args, "-dh")){
          updatedArgs = updatedArgs.patch(updatedArgs.indexOf("-dh"), Nil, 2)
        }
        processNorArguments(context, argString, checkedIargs, updatedArgs)
      }

    }
  }

  class GorNor() extends InputSourceInfo("GORNOR", CommandArguments(gornorOptions.mkString(" "), norValueOptions.mkString(" "), 1), isNorCommand = true) {

    override def processArguments(context: GorContext, argString: String, iargs: Array[String],
                                  args: Array[String]): InputSourceParsingResult = {
      processNorArguments(context, argString, iargs, args)
    }
  }

  /**
   * Header to report when a dictionary read with -asdict has no entries: the file header from the dictionary's
   * .meta if it has one, otherwise the default header for the dictionary type. Null if not a dictionary.
   */
  private def dictionaryHeader(dictFile: String, fileReader: FileReader): String = {
    val upper = dictFile.toUpperCase
    val meta: DictionaryTableMeta =
      if (DataUtil.isGord(upper)) new GorDictionaryTableMeta()
      else if (DataUtil.isNord(upper)) new NorDictionaryTableMeta()
      else return null
    meta.loadAndMergeMeta(fileReader, DataUtil.toFile(dictFile, DataType.META))
    meta.getFileHeader.mkString("\t")
  }

  /**
   * A .nord is read by the driver framework (NordIteratorFactory), like other data types: the source carries the
   * query's dictionary options.
   */
  def createNordIterator(fileName: String, args: Array[String], context: GorContext): GenomicIterator = {
    val hasFileFilter = CommandParseUtilities.hasOption(args, "-ff")
    val hasFilter = CommandParseUtilities.hasOption(args, "-f")
    val ignoreMissing = hasOption(args, "-fs")
    val tags = AnalysisUtilities.getFilterTags(args, context, doHeader = false).split(',').filter(x => x.nonEmpty)
    val sourceColumnName = CommandParseUtilities.stringValueOfOptionWithDefault(args, "-s", null)
    val options = new DictionaryOptions(if (hasFilter || hasFileFilter) tags.toSet.asJava else null, ignoreMissing,
      false, false, sourceColumnName, null, 0, Integer.MAX_VALUE, false, null, null, hasOption(args, "-h"))
    val session = context.getSession
    val fileReader = session.getProjectContext.getFileReader
    val source = new SourceRef(fileName, null, null, null, null, -1, null, -1, null, false,
      fileReader.getSecurityContext, fileReader.getCommonRoot)
    source.setDriverReference((file, securityContext, root, queryTime, lookup, s) =>
      new DictionarySourceReference(file, securityContext, root, queryTime, lookup, options, s), true)
    val iterator = source.iterate(new DefaultChromoLookup(), session)
    iterator.init(session)
    iterator
  }

  def createNordIteratorFromList(fileNames: Array[String], args: Array[String], context: GorContext): GenomicIterator = {
    val hasFileFilter = CommandParseUtilities.hasOption(args, "-ff")
    val hasFilter = CommandParseUtilities.hasOption(args, "-f")
    val ignoreMissing = hasOption(args, "-fs")
    val sourceColumnName = CommandParseUtilities.stringValueOfOptionWithDefault(args, "-s", "")
    val nordDict = new NorDictionaryTable("dummy", context.getSession().getProjectContext().getFileReader())
    for (fileName <- fileNames) {
      nordDict.insert(fileName);
    }
    val iterator = new NordIterator(nordDict, null, sourceColumnName, ignoreMissing, hasOption(args, "-h"))
    iterator.init(context.getSession)
    iterator
  }
}
