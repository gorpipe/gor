package org.gorpipe.gornew.adapters.scalabridge

import gorsat.Commands.{Analysis, CommandInfo}
import gorsat.process.{GenericSessionFactory, GorPipeCommands}
import org.gorpipe.gor.session.{GorContext, GorSession}

/**
 * Looks up old gorpipe pipe commands by name and builds ready-to-wrap `Analysis` instances for
 * `OldAnalysisAdapter`. This unlocks the ~107 old commands that gornew doesn't (yet) re-implement
 * natively.
 *
 * Usage:
 * {{{
 *   val ctx     = CommandRegistryAdapter.defaultContext()
 *   val factory = CommandRegistryAdapter.factory("WHERE", Array("Chrom = 'chr1'"), inputHeader, ctx)
 *   val plan    = new OldAnalysisAdapter(input, factory, schema)
 * }}}
 *
 * Notes:
 *  - `ensureRegistered()` is idempotent and lazy. Tests that need the full catalogue can call it
 *    once in `@BeforeClass` instead of building a context here.
 *  - The supplied `header` must be tab-separated and start with the column names — old commands
 *    inspect it during argument validation.
 *  - For commands that need session-level state (cache, drivers, auth) the supplied `GorContext`
 *    should be a real one, e.g. from `defaultContext()`.
 */
object CommandRegistryAdapter {

  private var registered = false

  def ensureRegistered(): Unit = synchronized {
    if (!registered) {
      // PipeInstance also points DynIterator at the query builder, which MAP, MULTIMAP, INSET
      // and every other command reading a file or a nested query open it with; without it they
      // failed with a NullPointerException outside the tests, which set it up themselves.
      gorsat.process.PipeInstance.initialize()
      registered = true
    }
  }

  /**
   * A command's arguments as old gorpipe hands them to it: split on spaces outside quotes, so a
   * quoted message or string with spaces in it stays one argument.
   */
  def splitArgs(args: String): Array[String] =
    if (args == null || args.trim.isEmpty) Array.empty[String]
    else gorsat.Commands.CommandParseUtilities.quoteSafeSplit(args.trim, ' ').filter(_.nonEmpty)

  /** Looks up an old-engine pipe command by name (case-insensitive). Throws if absent. */
  def lookup(name: String): CommandInfo = {
    ensureRegistered()
    val info = GorPipeCommands.getInfo(name)
    if (info == null) throw new IllegalArgumentException(s"Unknown gorpipe command: $name")
    info
  }

  /** Builds an `Analysis` for the named command with the supplied args and input header. */
  def buildAnalysis(name: String, args: Array[String], header: String, ctx: GorContext): Analysis = {
    val info = lookup(name)
    val argString = args.mkString(" ")
    val result = info.init(ctx, false, header, argString, args)
    if (result == null || result.step == null) {
      throw new IllegalStateException(s"Command $name returned no Analysis")
    }
    result.step
  }

  /** Convenience: returns a thunk suitable for the OldAnalysisAdapter constructor. */
  def factory(name: String, args: Array[String], header: String, ctx: GorContext): () => Analysis = {
    () => buildAnalysis(name, args, header, ctx)
  }

  /**
   * Builds a default GorSession + GorContext rooted at the current working directory, suitable for
   * stateless or session-tolerant commands. Callers that need project-rooted lookups should build
   * their own session via `GenericSessionFactory(root, cacheDir)`.
   */
  def defaultContext(root: String = "", cacheDir: String = "/tmp/gornew-cache"): GorContext =
    newSession(root, cacheDir, "").getGorContext

  /**
   * A new old-engine session rooted at `root`, whose file reader hands `securityContext` to the
   * storage drivers. Whoever asks for it closes it (see `BridgedOldEngine`).
   */
  def newSession(root: String, cacheDir: String, securityContext: String): GorSession = {
    ensureRegistered()
    val factory = new GenericSessionFactory(root, cacheDir)
    factory.setSecurityContext(securityContext)
    factory.create()
  }
}
