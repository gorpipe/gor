# GORpipe Architecture Overview

> Deep technical reference for contributors and integrators working on the GORpipe query engine. Covers the module layering, query execution pipeline, storage driver SPI, parallel execution, caching, and the authentication layer, with direct pointers into the source tree.

**Audience.** Engineers who need to navigate, modify, or extend the GORpipe codebase — adding pipe commands, storage drivers, macros; understanding how a query becomes results; or onboarding onto the codebase.

**Out of scope.** Per-command user reference (see `documentation/src/` for RST docs on each pipe command) and end-user tutorials (see `README.md` and `documentation/`).

**Companion docs.**
- `README.md` — installation and getting started.
- `CLAUDE.md` — fast build/test/extension cheatsheet.
- `docs/retry.md` — retry semantics across library, driver, and sub-query layers.
- `docs/design/datbase.md` — JDBC / SQL integration and `db://` URIs.
- `CONTRIBUTING.md` — contribution workflow.

---

## 1. Introduction

GORpipe is a declarative query engine for large-scale genomic and phenotypic tabular data. Its query language combines SQL-like operators with a Unix-shell-style pipe syntax, and the engine is built around the principle that genomic data is naturally **ordered** by `(chromosome, position)`. This order is a first-class invariant that drives range-based seeks, parallel partitioning, and merge-style joins across very large datasets.

The implementation is a mixed **Java 17 + Scala 2.13** codebase, built with Gradle. The query engine (pipe commands, parsing, analysis chaining) is predominantly Scala; the infrastructure layers (data model, storage drivers, authentication) are predominantly Java.

### Technology stack at a glance

| Layer | Technology |
|---|---|
| Languages | Java 17, Scala 2.13 |
| Build | Gradle with Groovy DSL; plugins in `buildSrc/` |
| Query grammar | ANTLR4 (`gortools/src/main/antlr/org/gorpipe/gor/GorScript.g4`) |
| CLI framework | picocli (`info.picocli:picocli`) |
| Testing | JUnit 4 for Java; ScalaTest + ScalaCheck for Scala |
| Config | `org.aeonbits.owner` for typed config beans |
| Cloud SDKs | AWS v2 (+CRT), Azure SDK, Google Cloud Storage, Oracle Cloud SDK |
| Serialization | Parquet (`parquet-hadoop`), HTSJDK (for SAM/BAM/VCF) |
| Compression | Gor's own (see `base/`), plus HTSJDK bgzip |
| Dependency pinning | refreshVersions plugin + `versions.properties` |
| Version | `VERSION` file at repo root (SemVer; `-SNAPSHOT` for dev) |

### How to read this document

Each section begins with the concepts and ends with file pointers. When a section references a file, the path is given relative to the repo root so you can jump directly. Code excerpts are kept to a few lines — the full implementation is almost always longer than what is shown.

---

## 2. Module Map and Dependency Graph

The Gradle build is composed of **10 subprojects**, registered in `settings.gradle`:

```
auth, base, model, documentation, gortools, drivers, util, test, external, gorscripts
```

### Dependency graph

```mermaid
graph TD
    base[base<br/>JSON, config, logging, compression]
    util[util<br/>DB pools, runtime helpers]
    auth[auth<br/>JWT / OAuth / roles]
    model[model<br/>Row, GenomicIterator,<br/>Analysis trait,<br/>SourceProvider SPI,<br/>FileCache, GorSession]
    drivers[drivers<br/>S3, Azure, GCS, OCI<br/>cloud SourceProviders]
    gortools[gortools<br/>ANTLR grammar, gorsat,<br/>command &amp; macro registries,<br/>GorExecutionEngine]
    gorscripts[gorscripts<br/>gorpipe, gor, gorshell,<br/>jessica, gormanager, gortool<br/>CLIs]
    test[test<br/>TestUtils + fixtures]
    external[external<br/>vendored third-party]
    documentation[documentation<br/>RST command docs]

    base --> auth
    base --> util
    base --> model
    util --> model
    auth --> model
    base --> drivers
    model --> drivers
    base --> gortools
    util --> gortools
    model --> gortools
    drivers -.runtimeOnly.-> gortools
    base --> gorscripts
    util --> gorscripts
    model --> gorscripts
    gortools --> gorscripts
    drivers -.runtimeOnly.-> gorscripts
    documentation -.runtimeOnly.-> gorscripts
    base --> external
    base --> test
    model --> test
    drivers --> test
    gortools -.api.-> test
```

Solid arrows are compile-time (`implementation` / `api`) dependencies. Dashed arrows are `runtimeOnly` — the driver classes are not on the compile classpath of `gortools` or `gorscripts`, so the query engine cannot statically reference S3-specific classes. Drivers are wired in at runtime through the `SourceProvider` SPI (see §5).

### Why `drivers` is `runtimeOnly`

This is a deliberate decoupling. `gortools` must compile and test without pulling in the AWS, Azure, GCS, and Oracle Cloud SDKs — those are heavy, version-sensitive dependencies. The query engine talks to data sources through the SPI in `model` (`org.gorpipe.gor.driver.SourceProvider`), and concrete driver implementations register themselves via `@AutoService(SourceProvider.class)` so that `ServiceLoader` picks them up at runtime. See §5.1.

### Module reference table

| Module | Primary language | Compile deps | Runtime-only deps | Purpose |
|---|---|---|---|---|
| `base` | Java | — | — | Foundational utilities: JSON/YAML parsing, typed config, logging bridges, compression, error types |
| `util` | Java | `base` | — | Higher-level utilities: DB connection pools, runtime helpers |
| `auth` | Java | `base`, `util` | — | Pluggable authentication/authorization with JWT, OAuth, platform roles |
| `model` | **Java + Scala** | `auth`, `base`, `util` | — | Core data model: `Row`, `GenomicIterator`, `Analysis` trait, `SourceProvider` SPI, `GorSession`, `FileCache`, built-in file/http/db providers |
| `drivers` | Java | `model`, `base` | — | Cloud-storage `SourceProvider` implementations (S3, Azure Blob, GCS, OCI) |
| `gortools` | **Scala** (+ Java) | `model`, `base`, `util` | `drivers` | The `gorsat` query engine: ANTLR grammar, pipe commands, analyses, macros, execution engine |
| `gorscripts` | Java | `gortools`, `model`, `base`, `util` | `drivers`, `documentation` | Picocli-based CLIs: `gorpipe`, `gor`, `gorshell`, `jessica`, `gormanager`, `gortool` |
| `documentation` | RST + Gradle | — | — | Packaged at runtime; 100+ RST files for per-command reference |
| `test` | Java + Scala | `base`, `model`, `drivers`; `api: gortools` | — | `TestUtils.runGorPipe(...)` and shared fixtures |
| `external` | Java | `base` | — | Vendored third-party code |

### Where each module lives

- `auth/src/main/java/org/gorpipe/gor/auth/`
- `base/src/main/java/`
- `util/src/main/java/`
- `model/src/main/java/` (Java) and `model/src/main/scala/gorsat/Commands/` (Scala — yes, some `gorsat.Commands` classes live under `model`, not `gortools`)
- `drivers/src/main/java/org/gorpipe/{s3,azure,googlecloudstorage,oci}/`
- `gortools/src/main/antlr/org/gorpipe/gor/GorScript.g4` (grammar)
- `gortools/src/main/scala/gorsat/` (the main Scala engine)
- `gorscripts/src/main/java/org/gorpipe/gor/cli/` (CLI entry points)
- `test/src/main/java/gorsat/TestUtils.java` (shared test entrypoint)

### The `gorsat` split

One counter-intuitive fact: the `gorsat` Scala package is split across **two Gradle modules**.

- `model/src/main/scala/gorsat/Commands/Analysis.scala` — the `Analysis` base class that every pipe step extends.
- `gortools/src/main/scala/gorsat/Commands/` — concrete `CommandInfo` classes like `Where`, `Join`, `Calc`.
- `gortools/src/main/scala/gorsat/Analysis/` — concrete `Analysis` subclasses like `WhereAnalysis`, `JoinAnalysis`.

This split exists because `Analysis` is part of the public API of `model` (anything that wants to emit rows into the gor pipe-step protocol needs to reference it), while the 100+ concrete commands belong with the engine. When searching for a class in the `gorsat` package, always check both `model/` and `gortools/` source roots.

---

## 3. The Model Layer — Core Abstractions

The `model` module defines the types that every other module revolves around. Understanding these five abstractions is a prerequisite for working anywhere in the codebase.

### 3.1 `Row` — the unit of streaming data

**File:** `model/src/main/java/org/gorpipe/gor/model/Row.java`

```java
public abstract class Row implements Comparable<Row>, ColumnValueProvider, Serializable {
    public String chr;
    public int pos;
    public boolean isProgress = false;
    public BinaryHolder bH;   // out-of-band attached data for efficiency
    // ... column accessors, comparison, serialization
}
```

`Row` is the per-row contract that flows through the entire query pipeline.

- `chr` and `pos` are public fields (not getters) — tight coupling is deliberate; these are accessed in inner loops.
- `compareTo` defines the genomic order: primary key is `chr` (string comparison), tiebroken by `pos`, then by the serialized representation of "other columns."
- `ColumnValueProvider` gives string/int/double accessors for the remaining columns.
- `BinaryHolder bH` is an escape hatch: some analyses attach pre-parsed objects to a row to avoid re-parsing in the next step.

Concrete `Row` implementations live in `model/src/main/java/org/gorpipe/model/gor/` (e.g. `RowObj`) and are created by iterators or analysis steps.

### 3.2 `GenomicIterator` — the streaming source

**File:** `model/src/main/java/org/gorpipe/gor/model/GenomicIterator.java`

```java
public interface GenomicIterator extends Iterator<Row>, RowSourceStats, AutoCloseable {
    void init(GorSession session);
    void setContext(GorContext context);
    String getSourceName();
    String getHeader();                 // tab-separated column names
    String[] getTypes();
    boolean seek(String chr, int pos);  // range seek — the hot path
    default void moveToPosition(String seekChr, int seekPos, int maxReads) { seek(seekChr, seekPos); }
    // ... additional info, ranges, context hooks
}
```

Every source of rows — a file, an HTTP stream, an S3 object, a database query, the output of an upstream pipe — is exposed as a `GenomicIterator`. The contract has three important properties.

1. **Ordered iteration.** Rows must come out in `(chr, pos)` order. The engine relies on this for merge-style joins.
2. **Range seek.** `seek(chr, pos)` is the primary performance lever. It advances the iterator to the first row at or after the position, using whatever index the source has (tabix, GORZ index, bgzip offsets, etc.). The default `moveToPosition` delegates to `seek` but implementations can override to read up to `maxReads` sequential rows before triggering a seek (this matters when the next position is only a few rows away).
3. **Session-bound lifecycle.** Iterators are initialized with a `GorSession` / `GorContext` before use and closed when the pipeline finishes.

### 3.3 `Analysis` — the pipe-step trait

**File:** `model/src/main/scala/gorsat/Commands/Analysis.scala`

```scala
abstract class Analysis() extends Processor with Cloneable {
  var pipeTo: Analysis = _
  var pipeFrom: Processor = _
  var nextProcessor: Processor = _

  def setup(): Unit = {}
  def process(r: Row): Unit = {
    if (alreadyFinished) throw new GorSystemException("Analysis step already finished", null)
    if (!wantsNoMore && nextProcessor != null) nextProcessor.process(r)
  }
  def finish(): Unit = {}
  def setRowHeader(header: RowHeader): Unit = {
    rowHeader = header
    if (isTypeInformationMaintained && pipeTo != null) pipeTo.setRowHeader(rowHeader)
  }
}
```

Every pipe step is an `Analysis`. The engine builds a chain of them, and rows flow from left to right through `nextProcessor.process(row)` calls.

Key contract points, each with a subtlety:

- **`setup()`** is called once before the first row. Allocate state here.
- **`process(r: Row)`** is called per row. The default implementation forwards to `nextProcessor` — subclasses override to filter, transform, or buffer. If a step wants to emit multiple rows per input (e.g. `UNPIVOT`), it calls `nextProcessor.process(...)` multiple times. If it wants to emit fewer, it just doesn't forward.
- **`finish()`** is called when the source runs out. This is where buffered analyses (e.g. `GROUP`, `SORT`) flush their state downstream.
- **`setRowHeader(header)`** propagates the schema forward *if* `isTypeInformationMaintained` is true. Steps that change types (e.g. `CALC` adding a new column) override `isTypeInformationMaintained` and `columnsWithoutTypes` so downstream steps know which columns have valid type info.
- **`pipeTo` / `pipeFrom`** form a doubly-linked list. The `|` operator in Scala (`this | to`) walks to the tail of the current chain and links `to` there.
- **`clone`** + **`init(cloned)`** — Analyses support deep cloning. This matters for PGOR/PARTGOR, where the same analysis chain is instantiated once per partition and run in parallel; cloning preserves the chain topology without sharing mutable state.

The "secured" lifecycle methods — `securedSetup`, `securedFinish` — wrap `setup` and `finish` so that if any step throws, every downstream step still gets `finish()` called (with the exception propagated). This guarantees resource cleanup even on failure.

There are **60+ concrete `Analysis` implementations** in `gortools/src/main/scala/gorsat/Analysis/`. Representative examples:

- `WhereAnalysis` — row filter.
- `CalcAnalysis` — adds computed columns.
- `JoinAnalysis` / `VarJoinAnalysis` — streaming merge joins that exploit the `(chr, pos)` order.
- `GroupAnalysis` — aggregation.
- `SortAnalysis` — external sort with on-disk spill.
- `LeftWhereAnalysis`, `LeftJoinAnalysis`, etc.

### 3.4 `SourceProvider` — the driver SPI

**File:** `model/src/main/java/org/gorpipe/gor/driver/SourceProvider.java`

```java
public interface SourceProvider {
    default void setConfig(GorDriverConfig config) {}
    default void setCache(FileCache cache) {}
    SourceType[] getSupportedSourceTypes();
    DataSource resolveDataSource(SourceReference context) throws IOException;
    DataSource wrap(DataSource source) throws IOException;
    GenomicIterator createIterator(DataSource source) throws IOException;
    default GenomicIteratorBase createMetaIterator(DataSource source, FileReader reader) throws IOException {
        return new DynamicRowIterator();
    };
    default Stream<SourceRef> prepareSources(Stream<SourceRef> sources) { return sources; }
}
```

A `SourceProvider` teaches the driver layer how to resolve, wrap, and iterate one kind of URL/URI. A URL like `s3://bucket/file.gor` is matched to its provider by `SourceType` (see `model/src/main/java/org/gorpipe/gor/driver/meta/SourceType.java`).

- `getSupportedSourceTypes()` — which `SourceType`s this provider handles.
- `resolveDataSource(SourceReference)` — raw resolution (no caching, no link-following). Returns a `DataSource`.
- `wrap(DataSource)` — apply decorators (caching, retry). Drivers that participate in caching return their source wrapped in `CachedSourceWrapper`; drivers that want retries return it wrapped in `RetryStreamSourceWrapper`.
- `createIterator(DataSource)` — produce a `GenomicIterator` from the wrapped source. This is where format detection happens (`.gor` vs `.vcf` vs `.parquet` vs …).

Built-in providers live in `model` itself: `FileSourceProvider`, `HTTPSourceProvider`, `DbSourceProvider`, `MemSourceProvider`, `SqlSourceProvider` (see `model/src/main/java/org/gorpipe/gor/driver/providers/`). Cloud providers live in `drivers/`. See §5 for the full story.

### 3.5 `GorSession` and `GorContext` — per-query state

**Files:**
- `model/src/main/java/org/gorpipe/gor/session/GorSession.java`
- `model/src/main/java/org/gorpipe/gor/session/GorContext.java`

A `GorSession` is the per-query container for:

- Project root, config, authentication state.
- The `FileReader` / `SourceProvider` registry (via `GorDriverFactory`).
- The result cache (`GorSessionCache`).
- The stats collector.
- The event logger.

`GorContext` is a narrower per-subquery context that wraps a session with nesting and timing information. `ScriptExecutionEngine` creates a new `GorContext` for each `CREATE` block; analyses report stats against their current context.

---

## 4. Query Execution Pipeline

This section traces a query from a command-line string all the way to output rows. Each subsection pins the description to specific files and classes.

### 4.1 Entry points

The engine has a single abstract base class that all entry points route through:

**File:** `gortools/src/main/scala/gorsat/process/GorExecutionEngine.scala`

```scala
abstract class GorExecutionEngine {
  var session: GorSession = _

  def execute(): Unit = {
    session = createSession()
    var iterator: PipeInstance = null
    val listener = session.getEventLogger

    session.getGorContext.start("")
    iterator = createIterator(session)
    val runner = createRunner(session)
    if (runner != null) runner.run(iterator.theInputSource, iterator.thePipeStep)
    session.getGorContext.end()
    listener.endSession()
  }

  protected def createSession(): GorSession
  protected def createIterator(session: GorSession): PipeInstance
  protected def createRunner(session: GorSession): GorRunner
}
```

Three template-method hooks, three concrete subclasses for the main entry points:

- **CLI** — `CLIGorExecutionEngine` (used by `GorPipe.main`).
- **Embedded / test** — `TestGorExecutionEngine` (used by `TestUtils.runGorPipe`).
- **Jessica (Scala API)** — `JessicaGorExecutionEngine` (used by the `jessica` CLI for scripting against the engine from Scala).

**CLI entry** — `gortools/src/main/scala/gorsat/process/GorPipe.scala`:

```scala
def main(args: Array[String]): Unit = {
  val commandlineOptions = new PipeOptions
  commandlineOptions.parseOptions(args)
  ...
  ConfigUtil.loadConfig("gor")
  DbConnection.initInConsoleApp()
  val executionEngine = new CLIGorExecutionEngine(commandlineOptions, null, null)
  executionEngine.execute()
}
```

**Embedded entry** — `test/src/main/java/gorsat/TestUtils.java` exposes `TestUtils.runGorPipe("gor ...")` which constructs a `TestGorExecutionEngine`, runs it, and collects output rows. This is the standard way integration tests exercise the engine.

The six CLIs defined in `gorscripts/build.gradle` all follow the picocli convention; each has a `className` main:

| Script | Main class | Purpose |
|---|---|---|
| `gorpipe` | `gorsat.process.GorPipe` | Batch query entry — what `make build` installs and what most docs reference |
| `gor` | `org.gorpipe.gor.cli.GorCLI` | Unified CLI for query + admin subcommands |
| `gorshell` | `org.gorpipe.gorshell.GorShell` | Interactive REPL using jline3 |
| `jessica` | `org.gorpipe.jessica.Jessica` | Scala scripting against the engine |
| `gormanager` | `org.gorpipe.gor.manager.TableManagerCLI` | GOR-dictionary / table CRUD |
| `gortool` | `org.gorpipe.gor.tools.GorToolsCLI` | Miscellaneous tooling (index, convert, etc.) |

### 4.2 Parsing and script preprocessing

The ANTLR grammar is at `gortools/src/main/antlr/org/gorpipe/gor/GorScript.g4`. Top-level rules:

```antlr
script: (def_macro | create_statement)* query_expression EOF;
create_statement: CREATE virtual_relation_name '=' query_expression EOS;
def_macro: DEF macro_name '=' macro_value;
query_expression: gornor_expression;
gornor_expression: gor_expression | nor_expression | pgor_expression;
gor_expression: (GOR | input_source | virtual_relation) options_and_args (PIPE pipe_command)*;
pipe_command: calc_command | where_command | replace_command | select_command
            | hide_command | rename_command | generic_command;
generic_command: IDENTIFIER options_and_args;
```

Two things to note:

1. **`generic_command` is the extension point.** Most pipe commands (JOIN, GROUP, ATMAX, LEFTJOIN, etc.) are not spelled out in the grammar — they match `generic_command: IDENTIFIER options_and_args`. Command lookup happens at runtime via the `commandMap` in `GorPipeCommands` (§4.3). This is why adding a new command does not require regenerating the grammar.
2. **Nested queries and virtual relations are first-class.** `nested_query: '<(' gornor_expression ')'` lets any argument position accept a full gor expression. `virtual_relation: '[' IDENTIFIER ']'` references a `CREATE` block by name.

Generated ANTLR sources land in `gortools/build/generated-src/antlr/main` — the `generateGrammarSource` Gradle task runs automatically before `compileScala` (see `gortools/build.gradle`, the `dependsOn` line).

#### Script-level preprocessing

**File:** `gortools/src/main/scala/gorsat/Script/ScriptExecutionEngine.scala`

```scala
def parseScript(commands: Array[String]): java.util.Map[String, ExecutionBlock] = {
  var creates = new ConcurrentHashMap[String, ExecutionBlock]()
  commands.foreach(command => {
    val (a, b) = ScriptParsers.createParser(command)
    if (a != "") {
      val vf = virtualFiles(b)
      val batchGroupName: String = validateCreateName(a)
      creates.put("[" + batchGroupName + "]", ExecutionBlock(batchGroupName, b, null, vf.toArray))
    } else {
      if (creates.contains("[]")) throw new GorParsingException("Only one final command is allowed")
      creates.put("[]", ExecutionBlock(GOR_FINAL, command, null, virtualFiles(command).toArray))
    }
  })
  creates
}
```

`ScriptExecutionEngine` is the orchestrator that turns a multi-statement script into a DAG of `ExecutionBlock`s. One execution block per `CREATE` plus one "final" block for the query that actually produces output.

The preprocessing pipeline:

1. **`DEF` alias expansion** — `DEF name = expression` entries are substituted inline wherever `name` appears.
2. **Include injection** — `include` keyword pulls in external scripts.
3. **Macro preprocessing** — macros (PGOR, PARTGOR, etc.) are expanded via `GorPipeMacros` (§4.6). A macro produces new query text which is fed back through preprocessing.
4. **Virtual-file resolution** — `virtualFiles(query)` scans the query for `[block_name]` references and records them as dependencies of the `ExecutionBlock`.
5. **Execution** — blocks are executed in dependency order (topological sort), each producing a cached result that later blocks can reference.

`ScriptParsers.createParser` (`gortools/src/main/scala/gorsat/Script/ScriptParsers.scala`) extracts `CREATE name = ...` structure using regex, not ANTLR — this is deliberate, because it runs before macro expansion.

### 4.3 Command lookup

**File:** `gortools/src/main/scala/gorsat/process/GorPipeCommands.scala`

```scala
object GorPipeCommands {
  var commandMap = Map.empty[String, CommandInfo]
  def addInfo(analysisInfo: CommandInfo): Unit = commandMap += (analysisInfo.name.toUpperCase -> analysisInfo)
  def register(): Unit = synchronized {
    if (commandMap.isEmpty) {
      addInfo(new gorsat.Commands.CountRows)
      addInfo(new gorsat.Commands.VerifyOrder)
      addInfo(new gorsat.Commands.LogLevel)
      // ... 100+ more
    }
  }
}
```

Every pipe command is represented by a `CommandInfo` subclass. The registry is a simple case-insensitive `Map[String, CommandInfo]`, populated once per JVM by `register()`. Tests and embedded users **must** call `GorPipeCommands.register()` before issuing queries, or the command will be rejected as unknown.

A `CommandInfo` carries:

- `name` — the identifier the grammar's `generic_command` matches against.
- `commandOptions` — flags such as `gorCommand` (can appear in a GOR expression), `norCommand` (can appear in a NOR expression), `memoryMonitorCommand` (subject to memory limits), `verifyCommand` (pure checker, no row mutation).
- `commandArguments` — expected option/value-option shape.
- `processArguments(...)` — parses arguments and returns a `CommandParsingResult` that wraps the `Analysis` instance to be spliced into the chain.

Lookup happens during chain assembly: the parser walks `PIPE pipe_command` tokens, each one resolves to a `CommandInfo` via `GorPipeCommands.getInfo`, and `processArguments` produces the `Analysis` that is linked into the chain with `|`.

### 4.4 Analysis chaining and row flow

Once all pipe commands have been resolved, you have a linked list of `Analysis` instances:

```
[Source iterator] → WhereAnalysis → CalcAnalysis → JoinAnalysis → GroupAnalysis → [Output]
```

The `|` operator in `Analysis.scala`:

```scala
def |(to: Analysis): Analysis = {
  if (pipeTo != null) pipeTo | to
  else {
    pipeTo = to
    nextProcessor = to
    to.from(this)
    if (rowHeader != null) setRowHeader(rowHeader)
  }
  this
}
```

walks to the tail and links the new step in, propagating the row header if one is already set. Once the chain exists, execution looks like:

1. **`setup`** is called head-to-tail via `securedSetup`.
2. **`setRowHeader`** is called on the head with the iterator's header; each step optionally forwards a modified header to its `pipeTo`. This is how column metadata propagates without every step having to re-compute it.
3. **`process(row)`** is called once per row from the source iterator. Each step forwards zero, one, or many rows via `nextProcessor.process(...)`.
4. When the iterator is exhausted, **`finish`** is called tail-to-head via `securedFinish`, giving buffered steps a chance to flush and ensuring cleanup runs even if an earlier step threw.

A step can signal "I've seen enough" by calling `reportWantsNoMore()`, which walks backward through `pipeFrom` setting `wantsNoMore = true`. Upstream steps then skip forwarding new rows, and the source iterator can stop reading. This is what lets `TOP 10` run in O(10) rather than scanning the entire file.

### 4.5 Iteration and output

**`GorRunner`** (see `model/src/main/java/org/gorpipe/gor/session/GorRunner.java`) drives the loop. It pulls rows from the source `GenomicIterator` and feeds each one into the head of the `Analysis` chain. The tail of the chain is typically an **Output** — a terminal `Analysis` that writes to stdout, to a file, or into an in-memory collector (for `TestUtils`).

For single-query execution this is one pass. For scripts with `CREATE` blocks, `ScriptExecutionEngine` runs each block's chain in dependency order, caching intermediate results either in memory or to the `FileCache` (§7).

### 4.6 Macros

**File:** `gortools/src/main/scala/gorsat/process/GorPipeMacros.scala`

```scala
object GorPipeMacros {
  var macrosMap = Map.empty[String, MacroInfo]
  def register(): Unit = synchronized {
    if (macrosMap.isEmpty) {
      addInfo(new gorsat.Macros.PGor)
      addInfo(new gorsat.Macros.PartGor)
      addInfo(new gorsat.Macros.TableFunction)
      addInfo(new gorsat.Macros.Parallel)
    }
  }
}
```

Macros are the expansion layer: they take a query fragment and rewrite it into new query text, which is then re-parsed. Four macros are registered out of the box:

- **`PGOR`** — parallel chromosome-split; see §6.
- **`PARTGOR`** — tag-based dictionary partitioning; see §6.
- **`TableFunction`** — expands a function-style table reference (e.g. a stored query with parameters) into the underlying query text.
- **`Parallel`** — `parallel -parts <n> ...` runs an arbitrary command in N partitions.

Macros extend `MacroInfo` (`gortools/src/main/scala/gorsat/Script/`) and return a `MacroParsingResult` that contains the expanded text plus any new `ExecutionBlock` dependencies. Macro expansion happens *before* command lookup — the output of a macro is fresh query text that goes through the whole pipeline.

---

## 5. Drivers Layer

The drivers layer is how GORpipe talks to anything that isn't already a local file. It is split between `model` (the SPI and built-in providers) and `drivers` (cloud implementations).

### 5.1 The SPI

The pluggable-driver design has four pieces:

1. **The interface** — `SourceProvider` (§3.4).
2. **The factory** — `GorDriverFactory.fromConfig()` returns the process-wide singleton driver. Implementation at `model/src/main/java/org/gorpipe/gor/driver/GorDriverFactory.java`.
3. **The dispatcher** — `PluggableGorDriver.instance()` (`model/src/main/java/org/gorpipe/gor/driver/PluggableGorDriver.java`) is what `fromConfig()` returns. It uses Java's `ServiceLoader` to discover all `SourceProvider` implementations on the classpath and dispatches `resolveDataSource` by matching the URL's `SourceType`.
4. **Registration** — each provider is annotated with `@AutoService(SourceProvider.class)` which generates a `META-INF/services/org.gorpipe.gor.driver.SourceProvider` file listing the class. `ServiceLoader` reads this file at runtime.

Because discovery is `ServiceLoader`-based, drivers do not need to be on the compile classpath of the code that uses them — which is why `gortools` has only a `runtimeOnly` dependency on `drivers`.

### 5.2 The source-type registry

**File:** `model/src/main/java/org/gorpipe/gor/driver/meta/SourceType.java`

`SourceType` enumerates protocol families: `FILE`, `HTTP`, `S3`, `AZURE`, `GS` (Google Storage), `OCI`, `DB`, `SQL`, `MEM`, etc. Each `SourceProvider` declares which types it handles via `getSupportedSourceTypes()`. When a URL arrives, the driver matches its scheme to a `SourceType` and dispatches to the matching provider.

### 5.3 Wrappers — caching and retry

**Files:**
- `model/src/main/java/org/gorpipe/gor/driver/providers/stream/sources/wrappers/CachedSourceWrapper.java`
- `model/src/main/java/org/gorpipe/gor/driver/providers/stream/sources/wrappers/RetryStreamSourceWrapper.java`
- `model/src/main/java/org/gorpipe/gor/driver/providers/stream/StreamSourceProvider.java`

`StreamSourceProvider` is the abstract base for any provider whose `DataSource` is a byte-stream (file-like). Its default `wrap` implementation layers on:

1. **`CachedSourceWrapper`** — if the driver supports caching, reads are satisfied from the `FileCache` (§7) on hit and populated to the cache on miss.
2. **`RetryStreamSourceWrapper`** — transient I/O errors (network blips, throttling) are retried with backoff. See `docs/retry.md` for the retry-layering semantics.

Both wrappers are transparent — downstream code sees a `DataSource` and does not know whether it is a raw S3 stream or a cached, retried, wrapped one.

### 5.4 Built-in providers (in `model`)

These ship with the engine and require no driver module:

- `FileSourceProvider` — local filesystem (`file://` or plain paths).
- `HTTPSourceProvider` — HTTP / HTTPS reads.
- `DbSourceProvider` / `SqlSourceProvider` — JDBC sources (`db://`, `sql://`); see `docs/design/datbase.md`.
- `MemSourceProvider` — in-process test sources.

### 5.5 Cloud providers (in `drivers`)

Under `drivers/src/main/java/org/gorpipe/`:

| Subpackage | Provider | SDKs |
|---|---|---|
| `s3/driver/` | `S3SourceProvider` | AWS SDK v2, including AWS CRT client for high-throughput |
| `azure/` | Azure Blob Storage provider | Azure SDK |
| `googlecloudstorage/` | GCS provider | google-cloud-storage |
| `oci/` | Oracle Cloud Object Storage provider | oci-java-sdk |

All are `@AutoService`-registered. Each provider handles authentication via that cloud's native credential chain (env vars, instance metadata, config files).

### 5.6 Worked example: `s3://bucket/x.gor`

Walking the URL through the stack:

1. `GorDriverFactory.fromConfig()` returns the singleton `PluggableGorDriver`.
2. `PluggableGorDriver` parses the URL, gets `SourceType.S3`.
3. It dispatches to the registered `S3SourceProvider` (discovered via `ServiceLoader`).
4. `S3SourceProvider.resolveDataSource(ref)` opens a direct S3 stream.
5. `S3SourceProvider.wrap(stream)` layers on `CachedSourceWrapper` then `RetryStreamSourceWrapper`.
6. `S3SourceProvider.createIterator(wrapped)` sniffs the `.gor` suffix and produces a `GorIterator` that parses the stream and yields `Row`s.
7. The `GorIterator` is returned to `PipeInstance`, which links it into the analysis chain.

---

## 6. Parallel Execution — PGOR and PARTGOR

Parallelism in GORpipe is built on top of query expansion. Rather than running a single query across multiple threads internally, the engine expands one query into many independent sub-queries and executes them in parallel, merging results at the end. Two macros drive this.

### 6.1 PGOR — chromosome-split parallelism

**File:** `gortools/src/main/scala/gorsat/Macros/PGor.scala`

`PGOR` rewrites a single query into a set of chromosome-ranged sub-queries:

```
pgor ... | calc x 1 | where pos < 1000000
```

becomes roughly:

```
create [chr1] = gor -p chr1 <( ... | calc x 1 | where pos < 1000000 );
create [chr2] = gor -p chr2 <( ... | calc x 1 | where pos < 1000000 );
...
gor [chr1] [chr2] ... [chrY] [chrM]
```

Key points:

- `SplitManager` (in `gorsat.Script`) computes the chromosome ranges. The default is whole-chromosome splits; `-split` options let callers control granularity.
- Each partition becomes `gor -p [range] <(original_query)>` — the original query text is textually embedded inside a nested subquery with a range filter.
- Result caching is via `getCachePath()` — if the same PGOR has been run before and the cache is still warm, partitions with a cached result skip execution entirely.
- `-nowithin` suppresses the "within range" filter that would otherwise be added per partition.
- `-gordfolder` writes partition results to a dictionary folder structure so downstream queries can open them as a GORD dictionary.

Commands that are order-sensitive across chromosomes (e.g. global TOP) are marked `ignoreSplitCommand` in their `CommandInfo` so PGOR knows not to split past them. See `GorPipeCommands.getWholeChromosomeSplitCommands`.

### 6.2 PARTGOR — tag-based partitioning

**File:** `gortools/src/main/scala/gorsat/Macros/PartGor.scala`

`PARTGOR` targets queries over GOR dictionaries (`.gord` files). A dictionary maps sample tags to underlying data files; instead of opening all files at once, `PARTGOR` splits the tag set into N buckets and runs the inner query once per bucket with a tag filter.

```
partgor -parts 10 -dict samples.gord <(gor samples.gord -f #{tags} | ...)
```

expands into ten copies of the inner query, each with a different `-f <tags>` filter. The macro placeholder `#{tags}` is substituted per bucket.

This matters for three reasons:

1. **File handle pressure.** Opening 10,000 sample files at once exhausts ulimits; opening 1,000 at a time in 10 sequential bucket-parallel runs does not.
2. **Cache locality.** If sample files are cached locally per bucket, keeping a bucket's files warm across a run maximizes cache hits.
3. **Memory pressure.** Per-sample state (buffers, parsers) scales with the number of open sources.

Options: `-parts <n>` (fixed partition count), `-partsize <n>` (per-partition sample count — mutually exclusive with `-parts`), `-dict <path>` (dictionary to partition), `-ff` (filter file for the tag set).

### 6.3 Lifecycle: where expansion happens

Both macros expand **before** the analysis chain is assembled. The expansion output is fresh query text, which goes back through `ScriptExecutionEngine.parseScript` → macro preprocessing (a second time; macros can be nested) → `ExecutionBlock` DAG → per-block analysis chains. By the time `GorExecutionEngine.execute()` runs, what was one `pgor` query is a DAG of single-partition `gor` queries that run through the normal pipeline.

Parallel execution of the partitions is delegated to a `GorParallelQueryHandler` (`model/src/main/java/org/gorpipe/gor/model/GorParallelQueryHandler.java`) — the CLI uses a local thread-pool implementation; server deployments inject a remote scheduler that dispatches partitions to worker pods.

---

## 7. Caching

There are three caches with distinct scopes and policies.

### 7.1 File cache (cross-query, on-disk)

**Files:**
- `model/src/main/java/org/gorpipe/gor/driver/providers/stream/FileCache.java`
- `model/src/main/java/org/gorpipe/gor/driver/providers/stream/sources/wrappers/CachedSourceWrapper.java`

`FileCache` is a bounded on-disk LRU. Its parameters — cache directory, max bytes, sweep interval — come from config. `StreamSourceProvider.setCache(cache)` injects the same cache instance into every stream-based provider, so S3, HTTP, Azure, GCS, and OCI all share one cache.

On read, `CachedSourceWrapper` intercepts the stream:

- **Hit.** Returns bytes from the local cache file; the remote stream is never opened.
- **Miss.** Opens the remote stream, tees bytes into a local cache file, serves reads out of the tee.
- **Eviction.** Periodic sweep removes the oldest files until total size is under `maxBytes`.

Because the cache is keyed by `(source, byte-range)` rather than by query, it is shared across queries and sessions. Two queries that both read the same S3 object will share cached bytes.

### 7.2 Result cache (per-session and persistent)

**File:** `model/src/main/java/org/gorpipe/gor/session/GorSessionCache.java`

`GorSessionCache` caches the **output** of a named `CREATE` block. When `ScriptExecutionEngine` runs a script, each `CREATE`'s result is written to a cache file whose name is a hash of the block's effective query text. Subsequent runs of the same script skip re-execution when the hash hits.

`PGOR` explicitly integrates with this via `getCachePath` — each chromosome partition has its own cache entry, so re-running a `pgor` after adding a new chromosome reuses the previously computed partitions.

### 7.3 Auth caches

**Files under `auth/`:**

- `PlainGorAuthCache` — caches resolved auth decisions for the "plain" (API-key) auth mode.
- `PlatformGorAuthCache` — caches platform auth lookups (see `PlatformAuth.java`).

These use Caffeine (`com.github.ben-manes.caffeine:caffeine`) for TTL-based in-memory caching of auth tokens and role resolutions — the only hot-path Caffeine usage in the driver/auth stack. The file and result caches are custom LRU + filesystem implementations because they need on-disk persistence.

---

## 8. Auth Module

The `auth` module is a small, self-contained pluggable auth layer that sits beside `base`/`util`. It is used by `model` (for file-access checks), by the GOR services downstream (query server, worker), and by any tool that needs to identify a user.

### 8.1 Main classes

All under `auth/src/main/java/org/gorpipe/gor/auth/`:

- **`GorAuth`** — the core contract: `authenticateUser`, `authorize`, `getUserInfo`. Every other auth impl implements this.
- **`GorAuthFactory`** — factory that picks an implementation based on configuration. Returns one of:
  - `NoAuth` — always-permit; used in dev/tests.
  - `PlainAuth` — API-key + hard-coded roles.
  - `PlatformAuth` / `PlatformJWTAuth` — platform-managed JWT with role claims.
  - `CsaAuth` — CSA-specific auth integration.
- **`GorAuthInfo`** / **`GeneralAuthInfo`** — user identity plus roles.
- **`GorAuthRoleMatcher`** / **`GorAuthSimpleRoleMatcher`** — role-based access control evaluation.
- **`AuthorizationAction`** — enumerates the action kinds that are permission-checked.
- **`SecurityPolicy`** — declarative policy describing which roles may perform which actions.
- **`CredentialsHandler`** — normalization of credentials from multiple sources (env, config, headers).
- **`AuthConfig`** — owner-typed config bean.
- **`PlatformSessionKey`** — session-scoped opaque key used by the platform auth flow.

### 8.2 Dependencies

Compile-time: `base`, `util` (via nebula's `internal` directive in `auth/build.gradle`).

Runtime: `java-jwt`, `microprofile-jwt-auth-api`, `google-http-client`, `retrofit2`, `jakarta.json-api`, `caffeine`, `logstash-logback-encoder`.

`smallrye-jwt` and `parsson` are test-only — used to produce test tokens.

### 8.3 How it plugs in

The `model` module declares a compile dependency on `auth` and uses `GorAuth`/`GorAuthInfo` on the file-access path. Callers choose an implementation via `GorAuthFactory`, which is configured per-deployment (env vars + owner config). The query engine never instantiates an auth implementation directly — it pulls one from the session.

---

## 9. Extension Points

The engine is explicitly designed for three common extensions. Each has a small number of steps and a canonical example in the source tree.

### 9.1 Adding a new pipe command

1. Create a `CommandInfo` subclass in `gortools/src/main/scala/gorsat/Commands/` — parses arguments and returns a `CommandParsingResult`.
2. Create the paired `Analysis` subclass in `gortools/src/main/scala/gorsat/Analysis/` — overrides `process(row)`, and if needed `setup`, `setRowHeader`, `finish`, `isTypeInformationMaintained`.
3. Register the `CommandInfo` in `GorPipeCommands.register()` in `gortools/src/main/scala/gorsat/process/GorPipeCommands.scala`.
4. Add tests under `gortools/src/test/` — call `GorPipeCommands.register()` and `GorInputSources.register()` before issuing queries.

Canonical example: `WhereAnalysis` (`gortools/src/main/scala/gorsat/Analysis/WhereAnalysis.scala`) and its companion `CommandInfo` in `gortools/src/main/scala/gorsat/Commands/`.

### 9.2 Adding a new storage driver

1. Create a package under `drivers/src/main/java/org/gorpipe/<provider>/` and implement `SourceProvider` from `model`.
2. Annotate the provider class with `@AutoService(SourceProvider.class)` — the `auto-service` annotation processor generates the `META-INF/services/org.gorpipe.gor.driver.SourceProvider` file.
3. Declare the scheme in `model/src/main/java/org/gorpipe/gor/driver/meta/SourceType.java` (add a new enum constant if none fits).
4. Return the correct `SourceType` from `getSupportedSourceTypes()`.
5. Decide whether you want caching and retry — if yes, route `wrap()` through `CachedSourceWrapper` / `RetryStreamSourceWrapper`.

Canonical example: `drivers/src/main/java/org/gorpipe/s3/driver/S3SourceProvider.java`.

### 9.3 Adding a new macro

1. Create a `MacroInfo` subclass in `gortools/src/main/scala/gorsat/Macros/`. Override `processArguments` to rewrite the query and return a `MacroParsingResult` with any new `ExecutionBlock` dependencies.
2. Register it in `GorPipeMacros.register()` in `gortools/src/main/scala/gorsat/process/GorPipeMacros.scala`.

Canonical example: `gortools/src/main/scala/gorsat/Macros/PGor.scala`.

### 9.4 Adding a new function (expression-level)

Functions in `CALC`/`WHERE`/`GROUP` expressions are registered in `FunctionRegistry` (`gortools/src/main/scala/gorsat/parser/FunctionRegistry.scala`), which uses reflection-based auto-discovery. Define the function (typically as a Scala method), annotate it correctly, and it becomes available in expressions.

---

## 10. Build and Test Layout

### 10.1 Gradle structure

- **`settings.gradle`** — registers the 10 subprojects.
- **`build.gradle`** (root) — applies cross-cutting plugins: refreshVersions (dependency pinning), nebula.lint, shadow (fat JARs), SonarQube, OWASP dependency-check, Jacoco.
- **`buildSrc/src/main/groovy/`** — the shared plugin scripts:
  - `gor.java-common.gradle` — JVM toolchain, Java 17, compiler args, code formatting.
  - `gor.java-library.gradle` — publishing to Maven (adds `maven-publish` config).
  - `gor.java-library-shadow.gradle` — variant that also produces a shaded JAR.
  - `gor.scala-common.gradle` — Scala 2.13 compile config.
  - `gor.java-application.gradle` — CLI distribution (`installDist`, `distZip`).

### 10.2 Versioning

- Project version: `VERSION` file at repo root (currently `5.9.0` at time of writing).
- Dependency versions: `versions.properties` at repo root, maintained by refreshVersions (`./gradlew refreshVersions`).
- Dev builds use `-SNAPSHOT` suffix; releases are cut via `make release-milestone-from-master MILESTONE=X.Y.Z`.

### 10.3 Tests

Tests are categorized via JUnit `@Category` annotations and run via separate Gradle tasks:

| Category | Task | Purpose |
|---|---|---|
| (default) | `./gradlew test` | Unit tests; must pass on every PR |
| `SlowTests` | `./gradlew slowTest` | Tests that exercise full queries over larger fixtures |
| `IntegrationTests` | `./gradlew integrationTest` | End-to-end tests including external services |
| `DbTests` | `./gradlew dbTest` | Tests that need a DB (Derby in-process by default) |

ScalaTest tests in `gortools` are **not** auto-discovered by Gradle's `test` task; run them with `./gradlew :gortools:testScala`.

Test data lives in the `tests/data/` git submodule (from the `gor-test-data` repository). Initialize with:

```bash
git submodule update --init --recursive
```

Embedded tests use `gorsat.TestUtils.runGorPipe("gor ...")` (`test/src/main/java/gorsat/TestUtils.java`). Before issuing queries, **tests must call** `GorPipeCommands.register()` and `GorInputSources.register()` — these are global once-per-JVM initializers and are not automatic.

### 10.4 Publishing

- `make publish-local` publishes to `~/.m2` (Maven Local). Dependents build with `-PuseMavenLocal`.
- CI publishes to the GeneDx / WuXi NextCode Maven repositories.

### 10.5 Docker

`make docker_build` produces a Docker image containing the `gor-scripts` distribution. The Helm chart for deployment lives in downstream service repos, not in this repository.

---

## 11. Putting It All Together — a Query, End to End

A concrete trace for:

```bash
gorpipe "gor s3://my-bucket/vars.gor | where col5 > 0.5 | top 1000"
```

1. **`gorpipe` script** → `java ... gorsat.process.GorPipe` (gorscripts).
2. `GorPipe.main` parses `PipeOptions`, initializes config, DB connections, and Logback.
3. `CLIGorExecutionEngine` is constructed with the command-line options.
4. `execute()` runs the `GorExecutionEngine` template:
   a. `createSession()` builds a `GorSession` with the driver factory, file cache, and auth.
   b. `createIterator(session)` parses the query:
      - `ScriptExecutionEngine.parseScript(commands)` identifies one "final" `ExecutionBlock`.
      - No `CREATE` or macros in this query, so it goes straight to chain assembly.
      - The parser walks `gor ... | where ... | top ...`:
        - `gor s3://my-bucket/vars.gor` — resolves via `GorDriverFactory` → `PluggableGorDriver` → `S3SourceProvider`. Returns a `GenomicIterator` wrapped with cache + retry.
        - `where col5 > 0.5` — grammar matches `where_command`; `WhereAnalysis` is linked.
        - `top 1000` — grammar matches `generic_command`; command lookup via `GorPipeCommands.getInfo("TOP")` finds `Top`'s `CommandInfo`; `TopAnalysis` is linked.
   c. `createRunner(session)` returns a `GorRunner`.
   d. `runner.run(iterator, pipeStep)` starts the loop.
5. Per-row processing:
   a. `GorRunner` pulls a row via `iterator.next()`.
   b. `WhereAnalysis.process(row)` evaluates `col5 > 0.5`; forwards if true.
   c. `TopAnalysis.process(row)` counts; after 1000 rows it calls `reportWantsNoMore()` to signal upstream to stop.
   d. Output step writes the row to stdout.
6. **Shutdown** — `GorRunner` closes the iterator, `securedFinish` is called tail-to-head, session ends, event logger writes final events.

Every arrow in that trace points at a file cited above.

---

## 12. Further Reading

- **`README.md`** — installation, basic usage.
- **`CLAUDE.md`** — fast reference for build/test commands and extension points.
- **`CONTRIBUTING.md`** — contribution workflow.
- **`docs/retry.md`** — retry semantics across library, driver, and sub-query layers.
- **`docs/design/datbase.md`** — JDBC, `db://` URIs, SQL integration.
- **`documentation/src/`** — per-command RST reference, one file per pipe command.
- **ANTLR grammar** — `gortools/src/main/antlr/org/gorpipe/gor/GorScript.g4` reads in a few minutes and is the ground truth for query syntax.
- **Generated grammar sources** — after `./gradlew :gortools:generateGrammarSource`, look in `gortools/build/generated-src/antlr/main` for `GorScriptParser.java` and the visitor interface.
