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

package gorsat.Macros

import gorsat.Commands.{CommandArguments, CommandParseUtilities}
import gorsat.Script.{ExecutionBlock, MacroInfo, MacroParsingResult}
import gorsat.Utilities.{AnalysisUtilities, MacroUtilities}
import gorsat.process.GorJavaUtilities
import org.gorpipe.exceptions.{GorDataException, GorParsingException, GorResourceException}
import org.gorpipe.gor.driver.linkfile.LinkFileUtil
import org.gorpipe.gor.model.FileReader
import org.gorpipe.gor.session.{GorContext, GorSession}
import org.gorpipe.gor.table.dictionary.gor.GorDictionaryCache
import org.gorpipe.util.Strings

import java.util
import scala.collection.mutable
import scala.jdk.CollectionConverters._

/**
  * The partgor macro expands a partgor query into gor queries with different input filters. Partgor support dictionary inputs
  * and a list of PN's to be used in the query. Partgor will then expand the query into gor commands with -f options which
  * have been pupulated based on input and bucker split options. Partgor macro required the input query to be a nested
  * query with the #{tags} replacement pattern. A partgor query 'partgor -dict [dictionary] -parts 5 <(gor [data] -f #{tags} ...)'
  * will result in 5 or less queries where the input dictionary has been split into 'gor [data] -f [tags per part] ...'.
  * Partgor support multiple split options but the main emphasis is to minimize open file handles and maximize cache hit rates.
  */
class PartGor extends MacroInfo("PARTGOR", CommandArguments("-gordfolder", "-s -p -f -ff -fs -nf -dict -parts -partsize -partscale", 1)) {

  override protected def processArguments(createKey: String,
                                          create: ExecutionBlock,
                                          context: GorContext,
                                          doHeader: Boolean,
                                          inputArguments: Array[String],
                                          options: Array[String],
                                          skipCache: Boolean): MacroParsingResult = {

    val tags = AnalysisUtilities.getFilterTags(options, context, doHeader)
    val dictionary = getDictionary(options, context.getSession)
    val partitionSplitMethod = getSplitMethod(options, context.getSession)

    val bucketMap = PartGor.readDictionaryBucketTagsFromFile(dictionary, tags, context.getSession.getProjectContext.getFileReader)

    validateTags(tags, bucketMap, context.getSession)

    val partitions = PartGor.groupTagsByBuckets(partitionSplitMethod, bucketMap, context.getSession.getSystemContext.getServer)

    val cmdToModify = if (CommandParseUtilities.isNestedCommand(inputArguments(0))) {
      CommandParseUtilities.parseNestedCommand(inputArguments(0), context.getSession)
    } else {
      throw new GorParsingException(s"PartGor requires a nested query as input. Current input is: ${inputArguments(0)}")
    }

    val extraCommands: String = MacroUtilities.getExtraStepsFromQuery(create.query)
    val parGorCommands = new util.LinkedHashMap[String, ExecutionBlock]()

    var cachePath: String = null
    val (hasDictFolderWrite, _, _, theCachePath, _) = MacroUtilities.getCachePath(create, context, skipCache)
    val useGordFolders = CommandParseUtilities.hasOption(options, "-gordfolder") || hasDictFolderWrite
    if (useGordFolders) {
      cachePath = theCachePath
      // Only clear the gord folder when the result is not already cached for this signature;
      // a cached result means the write is skipped at execution and the folder must survive
      // for the dictionary build (ENGKNOW-3656).
      if (cachePath != null && cachePath.length > 1
          && !MacroUtilities.fileCacheLookup(context, create.signature)._2) {
        context.getSession.getProjectContext.getSystemFileReader.deleteDirectory(cachePath)
      }
    }

    val theKey = createKey.slice(1, createKey.length - 1)
    var theDependencies: List[String] = Nil
    partitions.keys.foreach(partitionKey => {
      val parKey = "[" + theKey + "_" + partitionKey + "]"
      val theCmd =  PartGor.replaceTags(cmdToModify, partitions(partitionKey).toArray)
      var newCmd = if (!GorJavaUtilities.isGorCmd(theCmd)) {
        "gor " + theCmd
      } else if(useGordFolders && GorJavaUtilities.isPGorCmd(theCmd)) {
        val k = theCmd.indexOf(' ')+1
        theCmd.substring(0,k)+"-gordfolder nodict "+theCmd.substring(k)
      } else theCmd

      if (extraCommands.nonEmpty) newCmd += extraCommands

      parGorCommands.put(parKey, ExecutionBlock(create.groupName, newCmd, create.signature, create.dependencies, create.batchGroupName, cachePath))
      theDependencies ::= parKey
    })

    val gordict = if (useGordFolders) CommandParseUtilities.GOR_DICTIONARY_FOLDER_PART else CommandParseUtilities.GOR_DICTIONARY_PART
    var theCommand = partitions.keys.foldLeft(gordict) ((x, y) => x + " [" + theKey + "_" + y + "] " + y)

    val linkOptions = LinkFileUtil.extractLinkOptionData(create.query)
    if (!Strings.isNullOrEmpty(linkOptions)) {
      theCommand += " -link " + linkOptions
    }

    val linkMetaOptions = LinkFileUtil.extractLinkMetaOptionData(create.query)
    if (!Strings.isNullOrEmpty(linkMetaOptions)) {
      theCommand += String.format(" -linkMeta '%s'", linkMetaOptions)
    }

    if (useGordFolders && theDependencies.nonEmpty) {
      theCommand += MacroUtilities.columnsQueryOption(parGorCommands.get(theDependencies.head).query)
    }

    parGorCommands.put(createKey, ExecutionBlock(create.groupName, theCommand, create.signature, theDependencies.toArray, create.batchGroupName, cachePath, isDictionary = true))

    MacroParsingResult(parGorCommands, null)
  }

  override def preProcessCommand(commands: Array[String], context: GorContext): Array[String] = {
    standardGorPreProcessing(commands, context, "thepartgorquery")
  }

  def validateTags(tags: String, bucketMap: mutable.Map[String, (List[String], Int)], session: GorSession): Unit = {
    if (tags.nonEmpty) {
      val tagSet = tags.split(',').toList
      val tagsFound = bucketMap.keys.map(x => bucketMap(x)._1).fold(Nil)((t, x) => {
        x ::: t
      }).map(x => x -> true).toMap
      val temp = tagSet.filter(x => !tagsFound.contains(x))
      if (temp.nonEmpty) {
        throw new GorParsingException("Error in tag set - tags are not found in the dictionary: " + temp.slice(0, 100))
      }
    }
  }

  def getSplitMethod(largs: Array[String], session: GorSession): (String, Double) = {
    val hasParts = CommandParseUtilities.hasOption(largs, "-parts")
    val hasPartSize = CommandParseUtilities.hasOption(largs, "-partsize")
    val hasPartScale = CommandParseUtilities.hasOption(largs, "-partscale")

    val count = List(hasParts, hasPartScale, hasPartSize).count(_ == true)

    if (count > 1) {
      throw new GorParsingException("Error in split method - only one split method can be defined for partgor. Use -parts, -partsize or -partscale: ")
    }

    if (hasParts) {
      ("parts", CommandParseUtilities.doubleValueOfOption(largs, "-parts"))
    } else if (hasPartSize) {
      ("partsize", CommandParseUtilities.doubleValueOfOption(largs, "-partsize"))
    } else if (hasPartScale) {
      ("partscale", CommandParseUtilities.doubleValueOfOption(largs, "-partscale"))
    } else {
      ("", -1.0)
    }
  }

  def getDictionary(largs: Array[String], session: GorSession): String = {
    if (CommandParseUtilities.hasOption(largs, "-dict")) {
      CommandParseUtilities.stringValueOfOption(largs, "-dict")
    } else {
      throw new GorParsingException("Error in dictionary file - file missing. Use partgor with -dict and reference a dictionary file: ")
    }
  }
}

object PartGor {
  /**
   * Buckets and tags of a dictionary, read with the table classes (header lines, links and folders like any other
   * dictionary read).  The bucket map is built from the entries, as [[readDictionaryBucketTags]] builds it from lines.
   * Reads the table file, not a table provider: providers must serve what the file holds (see TableReadProvider).
   */
  def readDictionaryBucketTagsFromFile(fileName: String, tags: String, fileReader: FileReader): mutable.Map[String, (List[String], Int)] = {
    val entries = GorDictionaryCache.dictCache.getTable(fileName, fileReader).getEntries.asScala
    if (entries.isEmpty) {
      // A table on a missing path loads as empty.
      if (!fileReader.exists(fileName)) {
        throw new GorResourceException("Input source does not exist: " + fileName, fileName)
      }
      throw new GorDataException("Dictionary has no entries. Check " + fileName)
    }
    val first = entries.head
    if (first.getTags.isEmpty && Strings.isNullOrEmpty(first.getAlias)) {
      throw new GorDataException("Dictionary does only have one column and no tags. Check " + fileName)
    }
    if (first.getTags.nonEmpty) {
      // Entries with tags: partitions follow the tag combinations.
      // The entry's tags (empty tags already dropped) are the combination; no join and re-split.
      multiTagBucketMap(tags, entries.iterator.map(e => {
        if (e.getTags.isEmpty) {
          throw new GorDataException(s"Dictionary entry has no tags: ${e.getContentRelative}. Check $fileName")
        }
        java.util.Arrays.asList(e.getTags: _*)
      }), entries.size)(_.asScala.toList)
    } else {
      // Partitions follow the aliases: an entry without one would be partitioned as 'null' and never read.
      entries.find(e => Strings.isNullOrEmpty(e.getAlias)).foreach(e =>
        throw new GorDataException(s"Dictionary entry has no alias: ${e.getContentRelative}. Check $fileName"))
      // Deleted entries of a bucket are left out (their rows are filtered from the bucket).
      bucketMap(tags, entries.iterator.collect {
        case e if e.getBucket == null => ("", aliasItems(e.getAlias))
        case e if !e.isDeleted => (e.getBucket, aliasItems(e.getAlias))
      })
    }
  }

  def readDictionaryBucketTags(tags: String, numColumns: Int, dictContents: Array[String]): mutable.Map[String, (List[String], Int)] = {
    if (numColumns == 7) {
      multiTagBucketMap(tags, dictContents.iterator.map(x => x.split("\t")(6)), dictContents.length)(_.split(',').toList)
    } else {
      bucketMap(tags, dictContents.iterator.map(x => {
        val tempcols = x.split("\t")
        val bucksep = tempcols(0).indexOf('|')
        val bucket = if (bucksep != -1) tempcols(0).slice(bucksep + 1, tempcols(0).length) else ""
        (bucket, aliasItems(tempcols(1)))
      }).filter(_._1.slice(0, 2) != "D|"))
    }
  }

  private def aliasItems(alias: String): List[String] = if (alias.contains(",")) alias.split(',').toList else List(alias)

  /**
   * Partition items (aliases) per bucket ("" for files without one), with the number of items before tag filtering.
   * Buckets keep the order they first appear in.
   */
  private def bucketMap(tags: String, items: Iterator[(String, List[String])]): mutable.Map[String, (List[String], Int)] = {
    val taglist = tags.split(',').toSet
    val collected = mutable.LinkedHashMap.empty[String, (mutable.ListBuffer[String], Array[Int])]
    items.foreach { case (bucket, rowItems) =>
      val (buffer, count) = collected.getOrElseUpdate(bucket, (mutable.ListBuffer.empty[String], Array(0)))
      buffer ++= (if (tags == "") rowItems else rowItems.filter(taglist.contains))
      count(0) += rowItems.size
    }
    val bucketMap = mutable.HashMap.empty[String, (List[String], Int)]
    bucketMap.sizeHint(collected.size)
    collected.foreach { case (bucket, (buffer, count)) => bucketMap += (bucket -> (buffer.toList, count(0))) }
    bucketMap
  }

  /**
   * Multi-tag buckets: one bucket per distinct tag combination (comma-separated tags), named by its index in the order
   * the combinations first appear.  A combination listed more than once (e.g. one file per chromosome) counts once.
   * The set and the map are sized up front (at most `size` combinations); the map ends at the same table size as
   * when grown, so its iteration order is unchanged.
   */
  private def multiTagBucketMap[C](tags: String, tagCombinations: Iterator[C], size: Int)
                                  (items: C => List[String]): mutable.Map[String, (List[String], Int)] = {
    val taglist = tags.split(',').toSet
    val seen = mutable.HashSet.empty[C]
    seen.sizeHint(size)
    val combinations = mutable.ArrayBuffer.empty[C]
    tagCombinations.foreach(c => if (seen.add(c)) combinations += c)
    val bucketMap = mutable.HashMap.empty[String, (List[String], Int)]
    bucketMap.sizeHint(combinations.size)
    combinations.iterator.zipWithIndex.foreach { case (combination, index) =>
      val rowItems = items(combination)
      bucketMap += (index.toString -> (if (tags == "") rowItems else rowItems.filter(taglist.contains), rowItems.size))
    }
    bucketMap
  }

  def groupTagsByBuckets(partitionSplitMethod: (String, Double),
                         bucketTagsCount: scala.collection.mutable.Map[String, (List[String], Int)],
                         server: Boolean): scala.collection.immutable.Map[String, List[String]] = {
    var splitGroup = mutable.Map.empty[String, List[String]]


    def takeNfromList(N: Int, theList: List[String]): (List[String], List[String]) = {
      var take: List[String] = Nil
      var remain = theList
      var i = 0
      while (i < N && remain.nonEmpty) {
        take ::= remain.head
        remain = remain.tail
        i += 1
      }
      (take, remain)
    }

    def smallestGroup: (String, Int) = {
      if (splitGroup.keys.isEmpty) return ("", -1)
      var minKey = splitGroup.keys.head
      var minSize = splitGroup(minKey).length
      splitGroup.keys.foreach(x => if (splitGroup(x).length < minSize) {
        minKey = x
        minSize = splitGroup(x).length
        if (minSize == 0) return (minKey, minSize)
      })
      (minKey, minSize)
    }

    def largestBucket(useUnbuckettized: Boolean, targetGroupSize : Int): (String, Int) = {
      val theKeys = bucketTagsCount.keys.filter(x => useUnbuckettized || x != "")
      if (theKeys.isEmpty) return ("", -1)
      var maxKey = theKeys.head
      var maxSize = bucketTagsCount(maxKey)._1.length
      theKeys.foreach(x => if (bucketTagsCount(x)._1.length > maxSize) {
        maxKey = x
        maxSize = bucketTagsCount(x)._1.size
        if (maxSize >= targetGroupSize) return (maxKey, maxSize)
      })
      (maxKey, maxSize)
    }

    def splitToParts(suggestedSplitSize: Int): scala.collection.immutable.Map[String, List[String]] = {
      var targetGroupSize = 1
      /* Create the splits */
      var splitSize = suggestedSplitSize
      val usedParts = bucketTagsCount.map(x => x._2._1.size).sum
      var bucketSize = 1
      bucketTagsCount.filter(x => x._1 != "").foreach(x => if (x._2._1.size > bucketSize) bucketSize = x._2._1.size)
      if (bucketSize == 1) bucketSize = 100
      if (suggestedSplitSize < 1) splitSize = (usedParts.toFloat / bucketSize + 0.9999).toInt.max(1)
      targetGroupSize = 1.max(Math.round((usedParts * 1.0) / splitSize).toInt)


      if (suggestedSplitSize == -1 && bucketSize != 1 && Math.abs((targetGroupSize - bucketSize).toFloat / bucketSize) < 0.25) {
        targetGroupSize = bucketSize
        System.out.println("targetGroupSize2 "+targetGroupSize)
      }

      if (bucketTagsCount.keys.exists(_ == "")) {
        splitSize += 1 + bucketTagsCount("")._1.size / targetGroupSize
        System.out.println("splitSize "+splitSize)
      }

      splitIntoPartitions(splitSize,targetGroupSize)
    }

    def splitToPartSize(partSize: Int): scala.collection.immutable.Map[String, List[String]] = {
      var targetGroupSize = 1
      /* Create the splits */
      val usedParts = bucketTagsCount.map(x => x._2._1.size).sum
      var bucketSize = 1
      bucketTagsCount.filter(x => x._1 != "").foreach(x => if (x._2._2 > bucketSize) bucketSize = x._2._2)
      if (bucketSize == 1) bucketSize = 100
      var splitSize = (usedParts.toFloat / partSize + 0.999999).toInt.max(1)

      /* if (bucketTagsCount.keys.exists(_ == "")) {
        splitSize += 1 + bucketTagsCount("")._1.size / partSize
      } */

      targetGroupSize = partSize.max(1) /* (usedParts.toFloat/splitSize).toInt.max(1) a global variable use in splitIntoPartitions */
      splitIntoPartitions(splitSize,targetGroupSize)
    }

    def splitIntoPartitions(numberOfParts: Int, targetGroupSize: Int): scala.collection.immutable.Map[String, List[String]] = {
      for (i <- 1 to numberOfParts) splitGroup += (i.toString -> Nil)

      // System.out.println("numberOfParts "+numberOfParts)
      // System.out.println("targetGroupSize "+targetGroupSize)

      for (useUnbuckettized <- List(false, true)) {
        var keepOn = true
        while (keepOn) {
          val (minGroup, minSize) = smallestGroup
          val (maxBucket, maxSize) = largestBucket(useUnbuckettized,targetGroupSize)
          if (maxSize > 0) {
            val (a, b) = takeNfromList((targetGroupSize - minSize).max(1), bucketTagsCount(maxBucket)._1)
            if (a != Nil) {
              if (b.nonEmpty) bucketTagsCount += (maxBucket -> (b, 0)) else bucketTagsCount.remove(maxBucket)
              val temp = splitGroup(minGroup)
              splitGroup += (minGroup -> (temp ::: a))
            }
          }
          if (maxSize <= 0 || bucketTagsCount.keys.isEmpty) keepOn = false
        }
      }

      splitGroup.toList.filter(x => x._2.nonEmpty).map(x => (x._1, x._2.sorted)).toMap
    }

    def splitToPartScale(partScale: Double): Predef.Map[String, List[String]] = {
      // Find the maximum bucket size
      var bucketSize = 1
      bucketTagsCount.filter(x => x._1 != "").foreach(x => if (x._2._1.size > bucketSize) bucketSize = x._2._1.size)
      splitToPartSize((partScale * bucketSize).toInt)
    }

    partitionSplitMethod match {
      case ("parts", _) => splitToParts(partitionSplitMethod._2.toInt)
      case ("partsize", _) => splitToPartSize(partitionSplitMethod._2.toInt)
      case ("partscale", _) => splitToPartScale(partitionSplitMethod._2)
      case _ => splitToParts(-1)
    }
  }

  def fullFileName(session: GorSession, fileName: String): String = {
    var gorRoot = session.getProjectContext.getRoot.split(' ')(0)
    if (gorRoot.endsWith("/")) gorRoot = gorRoot.slice(0, gorRoot.length - 1)
    val aFile = fileName.replace( """\""", "/")
    val bFile = if (gorRoot == "") aFile else gorRoot + "/" + aFile
    val resultantFileName = if (bFile.startsWith("/") && bFile(1) != '/') "/" + bFile else bFile
    resultantFileName
  }

  val TAG_PLACEMENT_HOLDER = "#{tags}"
  val TAG_PLACEMENT_HOLDER_SINGLE_QUOTE = "#{tags:q}"
  val TAG_PLACEMENT_HOLDER_DOUBLE_QUOTE = "#{tags:dq}"

  def validateTagsInSubquery(subQuery: String): Unit = {
    val subQueryUpper = subQuery.toUpperCase

    if (!(subQueryUpper.contains(TAG_PLACEMENT_HOLDER.toUpperCase)
      || subQueryUpper.contains(TAG_PLACEMENT_HOLDER_SINGLE_QUOTE.toUpperCase)
      || subQueryUpper.contains(TAG_PLACEMENT_HOLDER_DOUBLE_QUOTE.toUpperCase))) {
        throw new GorParsingException(s"Error in $subQuery - sub-queries must include the #{tags}, #{tags:q} or #{tags:dq} option: ")
    }
  }
  
  def replaceTags(cmdToModify: String, tags: Array[String]) : String = {
    validateTagsInSubquery(cmdToModify)
    
    var replacedCmd = cmdToModify
    if (replacedCmd.contains(TAG_PLACEMENT_HOLDER)) {
      replacedCmd = replacedCmd.replace(TAG_PLACEMENT_HOLDER, tags.mkString(","))
    }
    if (replacedCmd.contains(TAG_PLACEMENT_HOLDER_SINGLE_QUOTE)) {
      replacedCmd = replacedCmd.replace(TAG_PLACEMENT_HOLDER_SINGLE_QUOTE, tags.map(x => "'" + x + "'").mkString(","))
    }
    if (replacedCmd.contains(TAG_PLACEMENT_HOLDER_DOUBLE_QUOTE)) {
      replacedCmd = replacedCmd.replace(TAG_PLACEMENT_HOLDER_DOUBLE_QUOTE, tags.map(x => "\"" + x + "\"").mkString(","))
    }

    replacedCmd
  }

}
