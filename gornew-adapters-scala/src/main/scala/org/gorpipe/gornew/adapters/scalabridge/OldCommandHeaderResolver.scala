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

  // What old commands do with columns, so the column flow can go through them.
  OldCommandAdapters.ensureRegistered()

  override def resolve(command: String, inputHeader: java.util.List[String], args: String): OldHeader = {
    val in      = inputHeader.asScala.toList
    val argsArr = if (args == null || args.trim.isEmpty) Array.empty[String] else args.trim.split("\\s+")
    val info    = CommandRegistryAdapter.lookup(command)
    val result  = info.init(gorContext, false, in.mkString("\t"), args, argsArr)
    val out     = if (result != null && result.header != null && result.header.nonEmpty)
                    result.header.split("\t").toList
                  else in
    val headerOnly = (result == null || result.step == null) && out.size == in.size
    new OldHeader(in.asJava, out.asJava, headerOnly)
  }
}

object OldCommandHeaderResolver {
  /** The header an old command gives for `input`'s header. */
  def resolve(gorContext: GorContext, command: String, input: org.gorpipe.gornew.api.Schema,
              args: String): OldHeader = {
    val names = new java.util.ArrayList[String]()
    var i = 0
    while (i < input.size()) { names.add(input.field(i).name()); i += 1 }
    new OldCommandHeaderResolver(gorContext).resolve(command, names, args)
  }
}
