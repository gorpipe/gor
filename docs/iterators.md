# Iterators and Iterator Interfaces in GORpipe

> Practical reference for the `GenomicIterator` contract and the forty-plus implementations that read, merge, filter, and wrap rows in the GORpipe engine. Read alongside `docs/architecture.md` §3.2 (which introduces the interface) and §4 (which explains where iterators plug into the analysis chain).

This document covers:

1. The iterator contract and lifecycle.
2. Base classes, adapters, and composition primitives.
3. Pushdown optimizations.
4. A catalog of concrete iterators, grouped by what they do.
5. How iterators are created, wired into a query, and closed.
6. How to write a new iterator.

---

## 1. The Contract — `GenomicIterator`

**File:** `model/src/main/java/org/gorpipe/gor/model/GenomicIterator.java`

```java
public interface GenomicIterator extends Iterator<Row>, RowSourceStats, AutoCloseable {
    void init(GorSession session);
    void setContext(GorContext context);
    String getSourceName();
    void setSourceName(String sourceName);
    boolean isSourceAlreadyInserted();
    void setSourceAlreadyInserted(boolean sourceAlreadyInserted);
    default void setRequestedRange(String chr, int pos, String stopChr, int stop) {}

    String getHeader();          // tab-separated column names
    void setHeader(String header);
    String[] getTypes();
    void setTypes(String[] types);
    String[] getAdditionalInfo();

    boolean seek(String chr, int pos);
    default boolean seek(String chr, int pos, int end) { return seek(chr, pos); }
    default void moveToPosition(String seekChr, int seekPos, int maxReads) { seek(seekChr, seekPos); }

    default boolean pushdownFilter(String gorwhere) { return false; }
    default boolean pushdownCalc(String formula, String colName) { return false; }
    default boolean pushdownSelect(String[] colList) { return false; }
    default boolean pushdownWrite(String filename) { return false; }
    default boolean pushdownCmd(String cmd) { return false; }
    default boolean pushdownGor(String cmd) { return false; }
    default boolean pushdownTop(int limit) { return false; }

    default GenomicIterator filter(Predicate<Row> rf) { return new FilteredIterator(this, rf); }
    default GenomicIterator select(int[] cols) { return new SelectIterator(this, cols); }
    default boolean isBuffered() { return false; }
    default ResourceMonitor getMonitor() { return null; }

    void close();
}
```

Every source of rows in GORpipe — a file, an HTTP stream, an S3 object, a database result, a merged fan-in of other iterators, the output of an external subprocess — implements this interface.

Three invariants that the engine depends on:

1. **Genomic ordering.** `next()` must return rows in non-decreasing `(chr, pos)` order. Most downstream operators (joins, merges) rely on this.
2. **Seekability.** `seek(chr, pos)` advances the iterator so that the next `next()` call returns the first row at or after `(chr, pos)`. Implementations backed by an index (tabix, GORZ seekable index, bgzip offsets) do this efficiently; unindexed implementations fall back to linear scan.
3. **Single-pass.** An iterator is consumed once. Re-reading requires `seek` back to the start, and not every implementation supports that — some (e.g. `BaseStreamIterator`) re-initialize themselves on seek rather than true-rewinding.

### Lifecycle

```
  construction
       │
       ▼
   init(session)      ← session-bound setup; driver config, auth,
       │                filesystem, cache all live on the session
       ▼
  setContext(ctx)     ← context narrows session for this subquery;
       │                stats collectors attach here
       ▼
  setRequestedRange?  ← optional hint for range-aware sources
       │
       ▼
  seek(chr, pos)?     ← optional; engine may call before first next()
       │                for PGOR partitions
       ▼
  hasNext() / next()  ← the hot loop
       │
       ▼
    close()           ← always called, even on exceptions, via the
                        securedFinish chain (§3.3 of architecture.md)
```

A few subtle points on the lifecycle:

- **`init` vs constructor.** Constructors should be cheap; expensive work (opening network streams, reading file headers) belongs in `init`. The engine sometimes constructs iterators speculatively — e.g. during query planning — and only calls `init` on the ones that actually end up in the plan.
- **`setContext` is separate from `init`.** `init(session)` configures the iterator for *reading*; `setContext` attaches the *measurement / tracing* infrastructure. Sources can be read without a context (tests do this); they will just emit no stats.
- **`setRequestedRange` is a hint.** Sources that know their data range can short-circuit if the requested range misses entirely. Default is no-op.
- **`close()` is idempotent.** The engine may call `close()` more than once in failure paths; implementations must tolerate this.
- **`isSourceAlreadyInserted`** is a flag the merge iterator uses to avoid double-prepending a "Source" column when iterators are stacked.

### Pushdown — moving work into the source

The seven `pushdown*` default methods let source iterators opt into query optimization. If the engine is about to insert a `where`, `calc`, `select`, `top`, or arbitrary `gor` command downstream, it first asks the source, "can you do this yourself?"

- **`pushdownFilter(gorwhere)`** — push WHERE clause. SQL sources translate it to a `WHERE` clause in the JDBC query. Parquet sources translate it to a predicate filter that skips row groups.
- **`pushdownCalc(formula, colName)`** — push a one-to-one map operation (a `CALC` step) into the source.
- **`pushdownSelect(colList)`** — push column projection. Parquet source only reads the selected columns from disk.
- **`pushdownTop(limit)`** — push `TOP N`. SQL sources add `LIMIT N`.
- **`pushdownGor(cmd)`** — push an arbitrary GOR command to a source that speaks GOR natively (remote gor service).
- **`pushdownWrite(filename)`, `pushdownCmd(cmd)`** — push sink and external command.

Each returns `true` on success. If `true`, the engine omits the corresponding `Analysis` step from the chain — the work is already done by the source. If `false`, the engine keeps the `Analysis` step in the chain and processes the rows normally. Most iterators return `false` for everything; sources that wrap a smarter system override what they can.

### `RowSourceStats` — optional metrics

`GenomicIterator` extends `RowSourceStats` (`model/src/main/java/org/gorpipe/gor/model/RowSourceStats.java`), which declares optional getters for:

- `getAvgSeekTimeMilliSecond`
- `getAvgRowsPerMilliSecond`
- `getAvgBasesPerMilliSecond`
- `getAvgBatchSize`
- `getCurrentBatchSize`, `setBufferSize`, etc.

The `MonitorIterator` wrapper populates these; unmonitored implementations return `0` or the defaults from `GenomicIteratorBase`.

---

## 2. Base Classes and Composition Primitives

### `GenomicIteratorBase`

**File:** `model/src/main/java/org/gorpipe/gor/model/GenomicIteratorBase.java`

Abstract base class that almost every concrete iterator extends. It provides:

- Backing fields for `header`, `types`, `sourceName`, `sourceAlreadyInserted`, `bufferSize`, `additionalInfo`.
- `GorContext` / `StatsCollector` plumbing via `initStats(ctx, sender, annotation)` and `incStat(...)`.
- Default `getBufferSize` / `setBufferSize` tied to `Pipes.rowsToProcessBuffer()`.
- Default implementations of every non-core method on the interface, so subclasses only have to implement `hasNext`, `next`, `seek`, and `close`.

The warning in the source is worth heeding:

```java
/**
 * WARNING:  If adding methods to this class those should also be added to GenomicIteratorAdapterBase.
 */
```

### `GenomicIteratorAdapterBase`

**File:** `model/src/main/java/org/gorpipe/gor/model/GenomicIteratorAdapterBase.java`

Wrapper base. Holds a reference to an underlying `GenomicIterator` and delegates every method to it by default. Wrappers extend this class and override only what they change — `FilteredIterator` overrides `next`, `BoundedIterator` overrides `hasNext` and `seek`, etc.

Use this any time you're decorating an existing iterator. Use `GenomicIteratorBase` when your iterator is the terminal data producer.

### Low-level helpers (`model/.../binsearch/`)

These are used inside file-format iterators to implement efficient seek, not as general-purpose iterators:

- **`IRowSource<T>`** (`model/src/main/java/org/gorpipe/gor/binsearch/IRowSource.java`) — generic `hasNext`/`getNext` interface used by seekable readers.
- **`SeekableIterator`** (`model/src/main/java/org/gorpipe/gor/binsearch/SeekableIterator.java`) — binary search over a seekable byte stream to locate a `(chr, pos)` offset.
- **`BufferIterator`** (`model/src/main/java/org/gorpipe/gor/binsearch/BufferIterator.java`) — buffered row reader on top of `SeekableIterator`.

### Composition primitives on the interface itself

```java
default GenomicIterator filter(Predicate<Row> rf)  { return new FilteredIterator(this, rf); }
default GenomicIterator select(int[] cols)         { return new SelectIterator(this, cols); }
```

You can compose any iterator functionally without writing a custom wrapper:

```java
GenomicIterator filtered = source.filter(r -> r.pos > 1_000_000);
GenomicIterator projected = filtered.select(new int[] {0, 1, 4, 7});
```

---

## 3. Catalog of Implementations

There are roughly **40+ iterator implementations** in `model/` and another handful in `gortools/`. The list below is not exhaustive — it covers the ones a contributor is most likely to encounter.

### 3.1 File-format readers (data producers)

These implement `GenomicIterator` directly (via `GenomicIteratorBase`) and turn bytes on disk / in a stream into `Row`s.

#### GOR native

- **`GorSeekableIterator`** — `model/src/main/java/org/gorpipe/gor/binsearch/GorSeekableIterator.java`. Reads a plain `.gor` file with a `.gori` index; binary-searches the index for `seek`.
- **`GorzSeekableIterator`** — `model/src/main/java/org/gorpipe/gor/binsearch/GorzSeekableIterator.java`. Same for the bgzipped `.gorz` variant; uses GORZ's block-offset index.
- **`GorIndexedFileIterator`** / **`GorMetaIterator`** / **`GorGzGenomicIterator`** — older / legacy GOR readers used by specific code paths.

#### VCF

- **`VcfFileIterator`** — text-mode VCF scanner.
- **`VcfSeekableIterator`** — tabix-indexed VCF with efficient seek.
- **`VcfIndexedFileIterator`** — VCF with accompanying `.idx`.
- **`VcfGzGenomicIterator`** / **`VcfGzTabixGenomicIterator`** — legacy wrappers over compressed VCFs.

All under `model/src/main/java/org/gorpipe/gor/driver/providers/stream/datatypes/vcf/` (and the `org.gorpipe.gor.model` package for the legacy ones).

#### Alignment formats

- **`BamIterator`** / **`BamFileIterator`** — SAM/BAM reader built on HTSJDK (`com.github.samtools:htsjdk`). Under `.../datatypes/bam/`.
- **`CramIterator`** — CRAM format, also HTSJDK-backed. Under `.../datatypes/cram/`.

#### Columnar and imputation

- **`ParquetFileIterator`** — Parquet reader built on `parquet-hadoop`; participates in pushdown (filter/select/top). Under `.../datatypes/parquet/`.
- **`BGenIterator`** — BGEN genotype-probability format, used for imputation pipelines. Under `drivers/bgenreader/`.

#### Sequence data

- **`SeqBasesGenomicIterator`** — iterates over raw DNA reference bases at each position; backed by an on-disk reference sequence.

### 3.2 Data-source iterators (non-file)

- **`DbGenomicIterator`** — iterates over JDBC results. Supports `pushdownFilter`, `pushdownSelect`, `pushdownTop` so that the SQL query itself narrows the result set. File: `model/src/main/java/org/gorpipe/gor/model/DbGenomicIterator.java`. See `docs/design/datbase.md`.
- **`DbNorIterator`** — for NOR-context (non-ordered) DB queries; drops the `(chr, pos)` ordering invariant.
- **`MemGenomicIterator`** — in-process rows stored in a buffer; used by `mem://` sources in tests. Under `model/src/main/java/org/gorpipe/gor/driver/providers/rows/sources/mem/`.
- **`StdInGenomicIterator`** — reads tab-separated rows from stdin. Used when `gorpipe` is invoked from a shell pipeline.
- **`TableModelIterator`** — iterates over a named table registered in the session.

### 3.3 Merging iterators (fan-in)

These take `N` input iterators (each already in genomic order) and produce one merged stream.

- **`MergeIterator`** — `model/src/main/java/org/gorpipe/gor/model/MergeIterator.java`. Priority-queue-based `k`-way merge-sort over `N` iterators. Can inject a "Source" column that tags each row with its origin. This is what's behind `gor file1.gor file2.gor file3.gor ...`. Opens all `N` sources up front.
- **`RangeMergeIterator`** — `model/src/main/java/org/gorpipe/gor/model/RangeMergeIterator.java`. Staged merge that only opens sources covering the current genomic range. Designed for GOR dictionary (`.gord`) queries where opening every underlying file up front would exhaust file handles.

### 3.4 Filtering and projection wrappers

All extend `GenomicIteratorAdapterBase`:

- **`FilteredIterator`** — row-level predicate filter. Constructor takes `Predicate<Row>`.
- **`BoundedIterator`** — restricts iteration to `[chr:pos, stopChr:stopPos)`. Short-circuits `hasNext` past the end.
- **`SelectIterator`** — column projection. Takes `int[] cols`, emits rows with only those columns.
- **`StreamWrappedGenomicIterator`** — adapts a Java `Stream<Row>` to the `GenomicIterator` interface.

### 3.5 Observational / diagnostic wrappers

- **`MonitorIterator`** — populates `RowSourceStats` on the wrapped iterator. Inserted by the engine when `--monitor` or stats collection is requested.
- **`EmptyIterator`** — a no-row iterator. Used as a placeholder when a source has no data in the requested range.
- **`DynamicRowIterator`** — buffered collector used for meta iterators and ad-hoc row collection. File: `model/src/main/java/org/gorpipe/gor/util/DynamicRowIterator.java`.

### 3.6 Process / streaming iterators (in `gortools`)

These live in `gortools/src/main/java/gorsat/process/` because they compose with the engine's execution model:

- **`ProcessIteratorAdaptor`** — runs an external subprocess (another `gor` command, or any shell command) and exposes its stdout as a `GenomicIterator`. This is how nested queries (`<(...)`) and `cmd { ... }` steps work.
- **`BaseStreamIterator`** — base class for `Supplier<Stream<String>>`-backed iterators. Supports re-initialization on `seek` by calling the supplier again.
- **`GorStreamIterator`** / **`NorStreamIterator`** — concrete `BaseStreamIterator` subclasses for GOR-context and NOR-context stream sources, respectively.

### 3.7 PipeInstance itself is an iterator

**File:** `gortools/src/main/scala/gorsat/process/PipeInstance.scala`

```scala
class PipeInstance(context: GorContext, outputValidateOrder: Boolean = false)
    extends gorsatGorIterator(context) {
  var thePipeStep : Analysis = _
  var theInputSource: GenomicIterator = _
  private var theIterator : GenomicIterator = _
  // ...
}
```

`PipeInstance` wraps "an `Analysis` chain driven by a `GenomicIterator`" as itself a `GenomicIterator` — which is how nested pipelines (`<(gor ... | ...)>`) compose. At the top level, `GorRunner` drives `PipeInstance.next()`; as a sub-source, it sits inside another query's chain exactly like any file-backed iterator.

---

## 4. How Iterators Are Created

There are three creation paths, all rooted in the driver / session layer.

### 4.1 From a URL — `SourceProvider.createIterator`

This is the normal path. `GorDriverFactory.fromConfig()` → `PluggableGorDriver` dispatches the URL to a `SourceProvider`; the provider's `createIterator(DataSource)` method produces the iterator.

```
URL  ──► SourceType detection  ──► SourceProvider (dispatched by type)
                                        │
                                        ├─ resolveDataSource(ref)        → raw DataSource
                                        ├─ wrap(raw)                     → cached + retried DataSource
                                        └─ createIterator(wrapped)       → GenomicIterator
```

The provider chooses the concrete class based on the file extension / content sniffing: `.gor` → `GorSeekableIterator`, `.gorz` → `GorzSeekableIterator`, `.parquet` → `ParquetFileIterator`, `.bam` → `BamIterator`, `.vcf.gz` → `VcfSeekableIterator`, and so on.

See `docs/architecture.md` §5.6 for the `s3://bucket/x.gor` worked example.

### 4.2 From a GOR query — `PipeInstance.createGorIterator`

**File:** `gortools/src/main/scala/gorsat/process/PipeInstance.scala`

```scala
object PipeInstance {
  // Set the dyniterator iterator create function
  DynIterator.createGorIterator = (context: GorContext) => createGorIterator(context)

  def createGorIterator(context: GorContext): PipeInstance = new PipeInstance(context)
}
```

`createGorIterator(context)` returns a fresh `PipeInstance` initialized for that context. Calling `processArguments(args)` on it parses the query, looks up commands, assembles the `Analysis` chain, and leaves the instance ready to iterate.

`PipeInstance.initialize()` is what every entry point calls to register the command / source / macro tables:

```scala
def initialize(): Unit = {
  GorPipeCommands.register()
  GorInputSources.register()
  GorPipeMacros.register()
}
```

### 4.3 From a sub-command — `DynIterator.createGorIterator`

**File:** `model/src/main/scala/gorsat/gorsatDynIterator.scala`

```scala
object DynIterator {
  var createGorIterator : GorContext => gorsatGorIterator = _
  // ...
}
```

`DynIterator` is a static forward-declared hook in the `model` module. `model` cannot depend on `gortools` (it's the other way around), but some code in `model` needs to spawn a sub-query — for instance, when opening a `.gord` dictionary that itself contains gor expressions, or when an iterator needs to evaluate a nested `<( ... )>`. `gortools` sets the `createGorIterator` lambda at `PipeInstance` class-load time, so `model` can call `DynIterator.createGorIterator(ctx)` without a compile-time dependency.

This is a deliberate dependency-inversion pattern: the lower layer (`model`) declares the hook, the upper layer (`gortools`) fills it in.

### 4.4 Ad-hoc construction in tests and subprocess wrappers

- **`TestUtils.runGorPipe(...)`** builds a `TestGorExecutionEngine`, which builds a `PipeInstance` internally — same path as the CLI.
- **`ProcessIteratorAdaptor`** constructs itself directly from a command line string and inherits from `GenomicIteratorBase` — no driver involved.

---

## 5. Pipeline Integration — Where Iterators Plug In

This section shows what happens between query parsing and the `GorRunner` loop.

### 5.1 `PipeInstance.theInputSource` and `thePipeStep`

Inside `PipeInstance`:

```scala
var thePipeStep   : Analysis        = _   // head of the Analysis chain
var theInputSource: GenomicIterator = _   // the source iterator
```

During `processArguments(args, ...)`:

1. The input-source expression (the part before the first `|`) is resolved to a `GenomicIterator` and assigned to `theInputSource`. This is typically the result of `SourceProvider.createIterator` (file) or `ProcessIteratorAdaptor` (subquery) or `MergeIterator` / `RangeMergeIterator` (multi-source).
2. Each pipe-command token is looked up in `GorPipeCommands.commandMap` (see `docs/architecture.md` §4.3); its `processArguments` returns an `Analysis` that is chained onto `thePipeStep` with `|`.
3. If the query has an implicit range (`-p chr1:1000000-2000000`), a `WithIn(range.chr, start, stop)` `Analysis` is prepended to the chain to enforce it.
4. `PipeInstance.injectTypeInferral(thePipeStep)` walks the chain and inserts `InferColumnTypes` steps wherever a downstream step needs types but an upstream step didn't maintain them.
5. A `BatchedPipeStepIteratorAdaptor(theInputSource, thePipeStep, combinedHeader, brsConfig)` is constructed and assigned to `theIterator`. This adapter is *also* a `GenomicIterator` — it pulls rows from `theInputSource`, feeds each into `thePipeStep.process(row)`, and buffers the analysis chain's output for `hasNext` / `next` consumers.

### 5.2 Pushdown during chain assembly

Before appending a step, `PipeInstance` calls the source's corresponding `pushdown*` method:

```scala
pushdown = theInputSource.pushdownGor(fullCommand)
```

If the source returns `true`, the step is *not* added to the chain — the source has absorbed it. `DbGenomicIterator`, `ParquetFileIterator`, and remote-GOR-service iterators are the main implementations that take advantage of this.

### 5.3 Seek flow for partitioned execution

When `PGOR` expands a query into partitions (`gor -p chr1:0-50000000 <(...)` etc.), each partition is run in a fresh `PipeInstance`:

1. The partition's command string includes `-p chr1:0-50000000`.
2. `PipeInstance.processArguments` sees the `-p` range, stores it.
3. After `theInputSource` is created, `setRequestedRange` + `seek` are invoked to position the iterator at `chr1:0`.
4. A `WithIn(chr1, 0, 50000000)` analysis at the head of the chain short-circuits any stragglers that come back past the range boundary.

### 5.4 `reportWantsNoMore` back-pressure

Top-side `Analysis` steps (e.g. `Top 10`) signal "stop feeding me" upward through `pipeFrom.reportWantsNoMore()`. `PipeInstance.close()` also calls this:

```scala
if (thePipeStep != null) thePipeStep.reportWantsNoMore()
```

`reportWantsNoMore` walks backward through the chain setting `wantsNoMore = true`, and `theInputSource` stops producing rows. This is how `gor bigfile.gor | top 5` reads five rows and stops, not the whole file.

### 5.5 Closing the pipeline

`PipeInstance.close()`:

```scala
override def close(): Unit = {
  if (theIterator != null) {
    theIterator.close()
    theIterator = null
    if (thePipeStep != null) thePipeStep.reportWantsNoMore()
  }
  if (context != null && context.getSession != null) context.getSession.close()
  isClosed = true
}
```

The single `theIterator.close()` cascades through `BatchedPipeStepIteratorAdaptor` to the underlying `theInputSource`; `securedFinish` on the analysis chain ensures every downstream `Analysis.finish()` runs even if an earlier step threw.

---

## 6. Writing a New Iterator

Pick the right base class:

- **Producing rows from an external byte source** → extend `GenomicIteratorBase`. Implement `hasNext`, `next`, `seek`, `close`, and populate `header` / `types`.
- **Wrapping an existing iterator** → extend `GenomicIteratorAdapterBase`. Override only what you change. (Heed the warning in `GenomicIteratorBase`: if you add a method on the interface, also add it to the adapter.)
- **Streaming from a `Supplier<Stream<String>>`** → extend `BaseStreamIterator` (in `gortools`).

Checklist:

1. **Ordering.** If your source produces rows out of `(chr, pos)` order, either sort internally or mark yourself as a NOR-context iterator. Mixing unordered rows into a GOR pipeline violates the engine's core invariant and will silently produce wrong results in joins and merges.
2. **`seek` semantics.** Return `true` if data is or may be available at or after `(chr, pos)`; return `false` only if you can prove the source is exhausted past that point. Implementations that can't truly seek may implement it as linear scan.
3. **`close` is idempotent.** Guard with `if (closed) return;` or equivalent.
4. **Stats.** Call `initStats(context, "my-source-name", annotation)` in your first `hasNext` / `next` if you want your iterator to report stats.
5. **Pushdown.** Implement `pushdown*` only where the source can actually do better than the engine. Incorrect pushdown (returning `true` when you didn't really apply the filter) produces silently wrong results.
6. **Buffering.** If your `next()` does internal batching, implement `isBuffered()` to return `true` — the engine uses this hint to decide whether to add its own batching layer.
7. **Registration.** If your iterator is produced by a new kind of URL, create a `SourceProvider` (see `docs/architecture.md` §9.2) and annotate it with `@AutoService(SourceProvider.class)`. If it's produced by a new pipe command, register a `CommandInfo` (see `docs/architecture.md` §9.1).
8. **Tests.** Put integration tests under the owning module's test source set, and call `GorPipeCommands.register()` + `GorInputSources.register()` at the start of tests that invoke the engine.

### Minimal skeleton

```java
public class MySourceIterator extends GenomicIteratorBase {
    private final MyReader reader;
    private boolean closed = false;
    private Row peeked = null;

    public MySourceIterator(MyReader reader, String header, String[] types) {
        this.reader = reader;
        setHeader(header);
        setTypes(types);
    }

    @Override
    public boolean hasNext() {
        if (closed) return false;
        if (peeked == null) peeked = reader.readNext();
        return peeked != null;
    }

    @Override
    public Row next() {
        if (!hasNext()) throw new NoSuchElementException();
        Row r = peeked;
        peeked = null;
        return r;
    }

    @Override
    public boolean seek(String chr, int pos) {
        peeked = null;
        return reader.seek(chr, pos);
    }

    @Override
    public void close() {
        if (closed) return;
        try { reader.close(); } finally { closed = true; }
    }
}
```

---

## 7. Quick Reference — When to Reach for Which

| You want to… | Use |
|---|---|
| Read a local `.gor` / `.gorz` file | `GorSeekableIterator`, `GorzSeekableIterator` — via `FileSourceProvider` |
| Read VCF with index | `VcfSeekableIterator` — via the VCF provider |
| Read columnar data with predicate pushdown | `ParquetFileIterator` |
| Read SAM/BAM alignments | `BamIterator` / `BamFileIterator` |
| Merge multiple ordered sources into one stream | `MergeIterator` (all upfront) or `RangeMergeIterator` (staged) |
| Apply a row-level filter inline | `iterator.filter(predicate)` → `FilteredIterator` |
| Project a subset of columns | `iterator.select(cols)` → `SelectIterator` |
| Restrict to a genomic range | `BoundedIterator` |
| Run a sub-pipeline and consume its output | `PipeInstance.createGorIterator(ctx)` or nested `<(...)` via `ProcessIteratorAdaptor` |
| Expose a `Stream<Row>` as an iterator | `StreamWrappedGenomicIterator` |
| Collect stats on an existing iterator | Wrap with `MonitorIterator` |
| Produce no rows | `EmptyIterator` |

---

## 8. Related Documentation

- `docs/architecture.md` §3.2 — `GenomicIterator` in the broader model layer.
- `docs/architecture.md` §4 — full query execution pipeline, where iterators feed the `Analysis` chain.
- `docs/architecture.md` §5 — `SourceProvider` SPI that creates iterators from URLs.
- `docs/retry.md` — retry behavior on top of iterators that go over the network.
- `docs/design/datbase.md` — `DbGenomicIterator` / `SqlSourceProvider` and how pushdown works against JDBC.
