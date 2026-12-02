package org.gorpipe.gornew.adapters.scalabridge

import org.gorpipe.gor.session.GorContext
import org.gorpipe.gornew.logical.OldHeader
import org.gorpipe.gornew.parser.OldCommandResolver

import scala.jdk.CollectionConverters._

/**
 * Asks old gorpipe for the header a command gives, the way old gorpipe itself does when it sets a
 * query up: by initialising the command for the header it is handed.
 *
 * A command that returns no step only changes the header — RENAME, PREFIX — and passes rows on as
 * they come, so its header is marked header-only. A command that returns no header leaves the
 * input's.
 */
class OldCommandHeaderResolver(gorContext: GorContext) extends OldCommandResolver {

  override def resolve(command: String, inputHeader: java.util.List[String], genomic: Boolean,
                       args: String): OldHeader = {
    val in      = inputHeader.asScala.toList
    val nor     = !genomic
    // Old gorpipe runs a command on NOR rows behind two placeholder columns, as if genomic.
    val given   = if (nor) OldCommandHeaderResolver.NorPrefix ++ in else in
    val argsArr = if (args == null || args.trim.isEmpty) Array.empty[String] else args.trim.split("\\s+")
    val info    = CommandRegistryAdapter.lookup(command)
    val result  = info.init(gorContext, nor, given.mkString("\t"), args, argsArr)
    val answered = if (result != null && result.header != null && result.header.nonEmpty)
                     result.header.split("\t").toList
                   else given
    val out = if (nor) OldCommandHeaderResolver.withoutNorPrefix(answered) else answered
    val headerOnly = (result == null || result.step == null) && out.size == in.size
    if (headerOnly) new OldHeader(in.asJava, out.asJava, true)
    else OldCommandAdapters.describe(command, in, out, if (args == null) "" else args, given, nor) match {
      case Some(d) => new OldHeader(in.asJava, out.asJava, false, d.from, d.reads)
      case None    => new OldHeader(in.asJava, out.asJava, false)
    }
  }
}

object OldCommandHeaderResolver {

  /** The placeholder columns old gorpipe puts in front of NOR rows. */
  val NorPrefix: List[String] = List("ChromNOR", "PosNOR")

  def withoutNorPrefix(header: List[String]): List[String] =
    if (header.take(2).map(_.toUpperCase) == NorPrefix.map(_.toUpperCase)) header.drop(2) else header

  /** The header an old command gives for `input`'s header. */
  def resolve(gorContext: GorContext, command: String, input: org.gorpipe.gornew.api.Schema,
              args: String): OldHeader = {
    val names = new java.util.ArrayList[String]()
    var i = 0
    while (i < input.size()) { names.add(input.field(i).name()); i += 1 }
    new OldCommandHeaderResolver(gorContext).resolve(command, names, input.genomicOrdered(), args)
  }
}
