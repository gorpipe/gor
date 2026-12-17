# gornew Development Log

Incremental delivery of the `gornew` Grove-style query engine for GORpipe. Each slice below corresponds to a self-contained deliverable that was built, tested, and parity-checked against the existing `gorpipe` engine before moving on.

---

## Slice 1 — MVP

Smallest end-to-end slice: parser → logical plan → optimizer → physical plan → execution, with the `OldGenomicIteratorDataSource` adapter giving the new engine access to every existing storage driver.

**API (`org.gorpipe.gornew.api`)**
- `DataType`, `Field`, `Schema` — typed columnar schema record.
- `ColumnVector` + `StringColumn`, `IntColumn`, `DoubleColumn`, `NullBitmap` — primitive-backed columnar storage with null bitmap per vector.
- `RecordBatch` — immutable batch record.
- `DataSource` → `Partition` → `CloseableBatchIterator` — pull-based batch iteration that extends `AutoCloseable`; try-with-resources cascades close down the tree.
- `ExecutionContext` (extends `AutoCloseable`) — project root, parallelism, query id, `open(path)`.
- Capability marker interfaces: `SeekableDataSource`, `SupportsFilterPushdown`, `SupportsProjectionPushdown`, `SupportsLimitPushdown`.

**Logical plan**
- Sealed `LogicalPlan` with `Scan`, `Selection`, `Projection`, `Limit`.
- Sealed `LogicalExpr` with `Column`, `Literal`, `BinaryExpr` + `BinaryOp` — typed, strict resolution (`'5' > 3` fails at plan time).

**Physical plan**
- `PhysicalPlan`, `PhysicalExpr`.
- Operators: `ScanExec`, `SelectionExec`, `ProjectionExec`, `LimitExec`.
- Expressions: `ColumnExpr`, `LiteralExpr`, `CompareExpr`, `AndExpr`, `OrExpr` — SQL three-valued-logic nulls throughout.

**Optimizer** — rule-based pipeline with `PredicatePushdownRule` (merges filters into capable sources) and `ProjectionPushdownRule` (narrows `Scan` to required columns).

**Parser** — hand-written tokenizer + recursive-descent parser for the GOR-pipe subset. Grammar: `gor <path> | top N | where <expr> | select <cols>`.

**Execution** — `SimpleContext`, `StdoutSink`, SLF4J + MDC query id, `logback.xml` auto-discovered.

**Adapters** — `OldGenomicIteratorDataSource` wraps any existing `GenomicIterator` with capability delegation; `OldSessionBridge` uses `PluggableGorDriver` so every existing storage driver (S3, Azure, GCS, OCI, local, HTTP, DB, Parquet, VCF, BAM, GORZ, memory, stdin) works without new code.

**DataFrame** — fluent builder (`DataFrame.scan(path, source).filter(...).limit(n).select(...)`).

**CLI** — `gornew --project <dir> --parallelism N --explain "<query>"` via picocli.

**Verification**
- `./gradlew :gornew:build` green.
- 22 unit tests + 2 integration tests pass.
- **3/3 parity queries byte-for-byte identical** to old gorpipe on top, where, select.

---

## Slice 2 — Operators

Arithmetic, functions, `CALC`, genomic-window `GROUP`, and two-source `MERGE`.

**Expressions & CALC**
- Arithmetic ops `+ - * / %` added to `BinaryOp`, with strict typing. `DIV` always promotes to `DOUBLE` to match GOR convention.
- `FunctionCall` logical + `FunctionCallExpr` physical. Functions registered in a static-map `FunctionRegistry` (user explicit choice).
- Built-in functions: `upper`, `lower`, `len`, `substr`.
- `calc <newcol> <expr>` pipe command that appends a computed column.

**GROUP (genomic windows)**
- Streaming aggregate per `(chr, bin)` — no in-memory hash table needed for genomic-ordered input.
- `AggFn` enum: `COUNT, SUM, MIN, MAX`. `AggSpec` record.
- `GroupWindow` logical + `GroupWindowExec` physical.
- Flags `-count`, `-sum <col>`, `-min <col>`, `-max <col>`. Default emits only `Chrom, bpStart, bpStop` to match old gorpipe.

**MERGE (binary, order-aware)**
- K-way merge on `(chr, pos)` when both inputs declare `genomicOrdered`; sequential concat otherwise.
- `Merge` logical (validates column-count and type match) + `MergeExec` physical with cursor-per-input row-level merge.

**Parser**
- Tokenizer handles `+ - * / %` plus unary minus.
- Precedence: `or < and < compare < addsub < muldivmod < unary < primary`.
- Identifier followed by `(` → function call.
- Commands: `calc <col> <expr>`, `group <binSize> [-count|-sum col|-min col|-max col]`, `merge <path>`.

**Adapter improvement** — `OldGenomicIteratorDataSource` defaults column 1 named `Pos`/`pos` to `INT` when the upstream iterator has no types header, matching GOR convention.

**Verification**
- 31 unit tests pass (9 new).
- **8/8 parity queries byte-for-byte identical** across new operators (top, where, select, calc, division, group, group-with-count, merge).

Known syntactic divergences (by design): `%` (gornew) vs `mod(a,b)` (old); gornew permits `select` without Chrom/Pos, old rejects.

---

## Slice 3 — Output & Sort

Write sink and external merge sort with spill-to-disk.

**WriteExec (TSV + `.gorz`)**
- `Write` logical + `WriteExec` physical. Terminal operator: drains upstream, writes file, emits no rows downstream (matches old gorpipe).
- Header line prefixed with `#` for parity.
- `.gorz` / `.gz` paths get `BlockCompressedOutputStream` (bgzip via HTSJDK); else plain TSV.
- Parent dir auto-created if missing; macOS `/tmp` symlink edge case handled.
- `write <path>` pipe command.

**SortExec (external merge sort with spill)**
- `Sort` logical + `SortExec` physical.
- Buffers rows into memory; when `spillThreshold` (default 100,000) exceeded, sort-and-spill to `java.io.tmpdir` as TSV.
- On finish: if no spills, emit sorted in-memory buffer; else spill remainder and k-way merge spill files via a `PriorityQueue` of cursors.
- Sort key: `(Chrom, Pos)` — columns 0 and 1. Validates that column 0 is STRING and column 1 is numeric at construction.
- Spill files registered with `deleteOnExit` and cleaned on iterator close.
- Emits 1024-row batches.
- `sort` pipe command.

**Verification**
- 36 unit tests pass (4 new: `WriteTest` for TSV + BGZF, `SortTest` with forced spill at threshold=2).
- **Write parity byte-identical** to old gorpipe for `.gor` output.
- `sort` divergence from old gorpipe is by design: old `sort <bin>` is a window-local sort (assumes mostly-ordered input); gornew's `sort` is a full external sort.

---

## Slice 4 — Scripts

Multi-statement scripts with CREATE blocks, inline `<(...)` subqueries, macro hook.

**Script framework**
- `Statement` — record holding optional name + body.
- `Script` — ordered list of statements; validates last is main.
- `ScriptParser` — splits by `;` outside strings/brackets; recognises `create <name> = <q>` syntax.
- `ScriptExecutor` — runs CREATE blocks in order to temp `.gor` files (with `#` header), registers each name → `TsvFileDataSource` in a `ScriptContext`, then drains main query into a sink.
- `ScriptContext` — decorates `ExecutionContext`, resolves `[name]` references to registered in-memory `DataSource`s.
- `TsvFileDataSource` — native gornew data source that reads a TSV file with a known schema, preserving column types across CREATE boundaries.

**Inline subquery rewriter**
- `ScriptParser.extractInlineSubqueries` rewrites `<(q)` → `[__anonN__]` and emits synthesized `CREATE __anonN__ = q` statements.
- Handles nested `<(...)` recursively; a `<(` is a subquery only when a source command (`gor`, `nor`, `pgor`, ...) follows it, so `Pos <(Count+1)` stays an expression; tracks bracket/paren depth and strings so splits only happen at true top level.

**Macro hook (PGOR/PARTGOR stubs in slice 4)**
- `Macro` interface (`name`, `apply(LogicalPlan) -> LogicalPlan`).
- `MacroRegistry` static map with `pgor` and `partgor` registered as identity transforms.
- Parser accepts `pgor <path>` / `partgor <path>` as source commands and runs the matching macro over the resulting `Scan`.
- Real partitioning/parallel rewrite deferred to slice 5.

**CLI integration** — `GornewCli` delegates to `ScriptExecutor.run()` for every query; `--explain` iterates each statement and prints logical / optimized / physical trees.

**Verification**
- 43 unit tests pass (7 new).
- **11/11 parity queries** against old gorpipe, including CREATE chains.

---

## Slice 5 — Parallelism

Multi-partition execution via `ExecutorService`; PGOR as a real per-chromosome partitioner.

**ExecutorService on ExecutionContext**
- Added `executor()` to `ExecutionContext` interface (default = single-thread executor).
- `SimpleContext` creates `Executors.newFixedThreadPool(--parallelism)` with named daemon threads `gornew-<queryId>-N`. Shut down with 5-sec await on `close()`.
- `ScriptContext` forwards `executor()` so nested queries share the same pool.

**Parallel multi-partition ScanExec**
- When `source.partitions()` returns >1 partitions, submits each to `ctx.executor()` with a dedicated `ArrayBlockingQueue` (capacity 4 batches).
- Consumer drains partitions in index order: since PGOR's partitions are non-overlapping chromosomes in sorted order, in-order drain is equivalent to row-level k-way merge at a fraction of the code.
- Poison-pill + cancel on close for clean shutdown; failure in a producer propagates to the consumer.

**PartitionedGenomicDataSource (per-chromosome)**
- Wraps a path; probes schema once via `PluggableGorDriver`.
- Exposes one `Partition` per standard human chromosome (`chr1..chr22, chrX, chrY, chrM`).
- Each partition opens its own `GenomicIterator`, seeks to `(chr, 0)`, and reads through a `ChromBoundedIterator` that stops at the first row with a different chromosome.

**PGOR hooked up** — Parser's `parseSource` detects `pgor <path>` and returns a `Scan` over a `PartitionedGenomicDataSource`. `gor` keeps single-partition behaviour.

**Verification**
- 44 unit tests + 2 integration tests pass (1 new: `ParallelScanTest` verifies multi-partition drain order).
- **9/9 parity queries byte-identical** including `pgor /tmp/x.gor` (parallel chr1+chr2 scan).
- `--parallelism N` flag respected end-to-end.

Known limitation at end of slice 5: stateful downstream ops (`top`, `sort`, `group`) applied globally over the merged stream, not per-partition. Addressed later in the follow-ups.

---

## Slice 6 — Native GOR Reader

Native readers for `.gor` and `.gorz` that bypass the old `GenomicIterator`.

**Native `.gor` reader (`GorFileDataSource`)**
- Reads plain TSV via `Files.newBufferedReader`.
- Infers schema from the `#Chrom\tPos\t...` header (with or without the `#`).
- Delegates batching/scanning to the refactored `TsvFileDataSource`.

**Native `.gorz` reader (`GorzFileDataSource`)**
- Reads BGZF-compressed TSV via HTSJDK's `BlockCompressedInputStream`.
- Schema inferred the same way as `.gor`, from the header line of the decompressed stream.
- Each scan opens a fresh stream.

**Shared infrastructure**
- `NativeSchemaInference.readSchema(BufferedReader)` — single helper both native readers use. Applies the GOR convention (column 1 named `pos`/`Pos` → `INT`), sets `genomicOrdered = true` when first two columns are `Chrom`/`Pos`.
- `TsvFileDataSource` refactored to accept a `Callable<BufferedReader>` stream factory. Header-skip logic tightened to always drop the first line.

**Routing (`OldSessionBridge`)**
- Local `.gor` / `.tsv`: always use `GorFileDataSource`.
- Local `.gorz`: inspect first 4 bytes. BGZF magic (`1f 8b 08 04`) → native `GorzFileDataSource`; otherwise fall through to `PluggableGorDriver` (old gorpipe's proprietary GORZ format is not BGZF).
- URLs and all other formats still flow through the old adapter.

**Verification**
- 48 unit tests + 2 integration tests pass (3 new in `NativeReaderTest`).
- **10/10 parity queries** byte-for-byte across all slices 1–6.

---

## Slice 7 — Scala Bridge Module

Sibling Gradle module bridging `gorsat.Commands.Analysis` → gornew `PhysicalPlan`.

**New module: `gornew-adapters-scala`**
- Sibling Gradle module added to `settings.gradle`.
- Plugins: `gor.java-library` + `gor.scala-common`.
- Depends on `:gornew`, `:gortools`, `:model`, `:base`. The only place in the gornew family where Scala lives — `gornew` itself stays Java-only as designed.

**`OldAnalysisAdapter`** (one Scala file)
- Takes a gornew `PhysicalPlan input`, a `() => Analysis` factory, and an `outputSchema`.
- Wraps the supplied `Analysis` with a trailing `SinkAnalysis` (`pipeTo`) that captures emitted rows.
- Calls `setRowHeader(RowHeader(names, types))` from the input schema, then `securedSetup(null)`.
- Per upstream `RecordBatch`: serialises each row to a tab-delimited line, builds a `RowBase`, calls `head.process(row)`. Drains the sink after each input batch.
- Emits gornew `RecordBatch`es of up to `outBatchSize` (default 1024) rows.
- On upstream end calls `head.securedFinish(null)`, drains the sink, emits final batch.
- Type mapping for `RowHeader`: `INT`→`I`, `LONG`→`L`, `DOUBLE`→`D`, `BOOLEAN`→`B`, else `S`.

**Verification**
- 2 unit tests in `OldAnalysisAdapterTest` (Java, JUnit 4): pass-through `Analysis` and a custom filter `Analysis`. Both green.
- gornew unit tests (48) + integration tests (2) still green — no regression.

---

## Slice 8 — More Sources

URL-based sources (HTTP, S3, cloud, DB) exercised end-to-end via the existing adapter.

**URL-based sources via the existing adapter** — all URL schemes route through `OldSessionBridge.openDataSource()` → `PluggableGorDriver.instance().createIterator(new SourceReference(url))` → existing `SourceProvider` ServiceLoader. Supported schemes (free, no new code in `gornew`): `http://`, `https://`, `s3://`, `gs://`, `az://`, `oci://`, `sql://`, `db://`, `cmd://`, `mem://`.

**URL routing checks (`UrlRoutingTest`)** — verifies `splitOnPipe` correctly preserves `://` inside source paths.

**HTTP integration test (`HttpSourceIT`)**
- Spins up a JDK in-process `com.sun.net.httpserver.HttpServer` on `127.0.0.1` with an ephemeral port.
- Serves a tiny `.gor` file at `/test.gor` with proper `Content-Length` and `Accept-Ranges` headers.
- Handles `HEAD` requests separately (the old `HTTPSource` issues HEAD first to discover content length).
- Runs `gor http://127.0.0.1:<port>/test.gor | top 2` end-to-end through `QueryParser` → `Optimizer` → `QueryPlanner` → `PhysicalPlan.execute(SimpleContext)`.

**Parity skill updated** — `.claude/skills/gor-parity/SKILL.md` now lists the full feature set across slices 1–8 and documents known intentional divergences.

**Verification**
- 50 unit tests + 3 integration tests (1 new: `HttpSourceIT`).
- All pass.

**No new production code in `gornew` for slice 8** — it was about exercising and documenting capabilities the existing adapter chain already provides.

---

## Follow-ups (post-slice 8)

Five targeted improvements after the main slice work.

### #43 · Per-partition PGOR (true semantics)

Closed the known limitation from slice 5: stateful ops after `pgor` now apply per-chromosome, matching old gorpipe exactly.

- **`LogicalPlanRewriter`** — immutable-tree replace visitor; walks all logical plan subtypes (`Scan`, `Selection`, `Projection`, `Limit`, `Calc`, `GroupWindow`, `Merge`, `Write`, `Sort`) and swaps a target node with a replacement. Untouched subtrees are reused by reference.
- **`SinglePartitionDataSource`** — thin wrapper exposing a single `Partition` as a `DataSource`.
- **`PartitionedPlanExec`** — physical operator that takes `List<PhysicalPlan>` sub-plans, submits each to the context's `ExecutorService` with a bounded queue, and drains them in order (non-overlapping chromosomes guarantee ordered output across partitions).
- **`PgorExpansion.plan(logical, planner)`** — detects a `Scan` whose source is a `PartitionedGenomicDataSource`; for each chromosome partition, rewrites the plan tree to use a `SinglePartitionDataSource`, plans each sub-plan, wraps them in `PartitionedPlanExec`. When no PGOR scan is present, plans normally.
- **`ScriptExecutor`** — materialisation and final-query planning both route through `PgorExpansion.plan()`.

**Verified: `pgor /tmp/x.gor | top 2` byte-identical to old gorpipe.**

### #44 · CommandRegistryAdapter (old commands by name)

Closes the loop on accessing the ~107 remaining old gorpipe commands.

- **`CommandRegistryAdapter`** (Scala, in `gornew-adapters-scala`):
  - `ensureRegistered()` — idempotent; calls `GorPipeCommands.register()` + `GorInputSources.register()`.
  - `lookup(name): CommandInfo` — case-insensitive old-command lookup.
  - `buildAnalysis(name, args, header, gorContext): Analysis` — parses args via `CommandInfo.init`, returns the ready-to-wrap `Analysis`.
  - `factory(name, args, header, gorContext): () => Analysis` — convenience thunk for `OldAnalysisAdapter`.
  - `defaultContext(root, cacheDir): GorContext` — builds a real `GorSession` via `GenericSessionFactory`, for commands that need session state.
- **`CommandRegistryAdapterTest`** — wires the real old `TOP 2` command from `GorPipeCommands.commandMap` into a gornew pipeline; asserts the first 2 rows emerge. Proves end-to-end that the remaining old commands are reachable with just a name + args.

### #45 · Native PARTGOR over `.gord` dictionaries

- **`GordDictionaryDataSource`** — parses a `.gord` file (tab-separated, one underlying data file per line, comments `#` ignored, paths resolved relative to the dict file). Schema inferred from the first entry. One `Partition` per dict line; each partition opens its own source via native reader (`GorFileDataSource` / `GorzFileDataSource`) or falls back to `PluggableGorDriver`.
- **Parser** — `partgor <path>`: if the path is a local `.gord`, use `GordDictionaryDataSource`; otherwise fall through to `PartitionedGenomicDataSource` (per-chromosome). Both PGOR and PARTGOR now share the same per-partition execution engine.
- **`PartgorTest`** — writes a tiny 2-file dict on disk, loads it, verifies 4 rows from both files arrive across 2 partitions with the correct schema.

### #46 · `.gorz.gori` index for seekable BGZF

- **`GoriIndex`** — parses `GORIv2` index files: skips `##` comment lines, parses `chr\tpos\tvfp` entries, tolerates malformed lines. Exposes `chromosomes()`, `firstVfpFor(chr)`, `entries()`, and `size()`. The returned `vfp` (long) is directly consumable by `BlockCompressedInputStream.seek(long)` for O(1) chromosome seeks when a BGZF `.gorz` has a matching `.gori`.
- **`GoriIndexTest`** — loads a synthetic `GORIv2` index, asserts chromosome ordering and vfp lookups, verifies malformed-line tolerance.
- Physical integration (using the index inside `GorzFileDataSource` for seek) is the obvious next step; the parser + index API is in place.

### #47 · Test base for old-engine registration

- **`OldEngineTestSupport.ensureOldEngineReady()`** — one-liner helper that registers `GorPipeCommands` + `GorInputSources` once per JVM. Synchronized; idempotent.
- `CommandRegistryAdapterTest` uses it for its `@BeforeClass`.

---

## Known Divergences from Original GOR

Every behavioural difference between `gornew` and old `gorpipe`, categorised. Some are deliberate design choices, some are scope limitations, some are format/implementation constraints. The `/gor-parity` skill uses this list as its reference for explaining non-zero diffs.

### Expression and function syntax

| Area | gornew | old gorpipe | Status |
|---|---|---|---|
| Modulo | `a % b` operator | `mod(a, b)` function | Deliberate; gornew also supports `mod` via function registry if added |
| String literals | Single quotes only: `'chr1'` | Single quotes | Parity |
| Boolean ops | `and`, `or` (case-insensitive) | `and`, `or` | Parity |
| Comparison | `=`, `!=`, `<`, `<=`, `>`, `>=` | Same | Parity |
| Arithmetic | `+`, `-`, `*`, `/`, `%` | `+`, `-`, `*`, `/`, `mod()` | Parity on `+ - * /`; see modulo row |
| Integer division | `/` always returns DOUBLE | Same | Parity (after slice-2 fix) |
| Unary minus | `-x` supported | Same | Parity |
| Function registry | Static map: `upper`, `lower`, `len`, `substr` | Much larger function library | Gap — reach the rest via `OldAnalysisAdapter` + `CommandRegistryAdapter` |
| Type coercion | A comparison with one numeric operand parses the text side as a number; text that does not parse falls back to a string comparison. String-to-string stays lexicographic. | Permissive: auto-coerces strings to numeric | Parity for the common case (`where Depth > 5` on an untyped column); string-to-string still differs |

### Null semantics

| Area | gornew | old gorpipe |
|---|---|---|
| Null representation | Per-vector null bitmap | Empty string or `Integer.MIN_VALUE`/`Double.NaN` sentinels |
| Three-valued logic | `null = 5` → null; `WHERE null` drops the row | Sentinel-based two-valued logic |
| Output formatting | Nulls rendered as empty strings in TSV | Same in TSV output |

TSV output matches for non-null data. Pure-null comparison edge cases may differ.

### Ordering and seek

| Area | gornew | old gorpipe |
|---|---|---|
| Genomic ordering | Optional `Schema.genomicOrdered` capability; source declares | Invariant enforced by engine |
| `select` without Chrom/Pos | Allowed; `genomicOrdered` flag clears on projection | Rejected at runtime with `"Position is invalid"` |
| Seek on arbitrary sources | Via `SeekableDataSource` capability marker; not all sources implement | All `GenomicIterator`s implement `seek` (linear-scan fallback) |
| Non-ordered (NOR) data | Valid; `genomicOrdered=false` in schema | Separate NOR context on session |

### Operators and commands

| Operator | gornew | old gorpipe |
|---|---|---|
| `top N` | Global N rows from stream | Same, but error if output not Chrom/Pos-ordered |
| `where <expr>` | Typed AST, strict | Auto-coercing |
| `select <cols>` | Arbitrary columns (may drop Chrom/Pos) | Requires Chrom/Pos at start of output |
| `calc <col> <expr>` | Typed arithmetic + functions | Wider expression surface via CalcLib |
| `group <bin>` | Emits `Chrom, bpStart, bpStop` by default | Same default |
| `group <bin>` options | Full old surface: `-gc -ic -fc -sc/-ac -len -s` and the `-count -cdist -min -med -max -dis -set -lis -avg -std -sum` flags. gornew's `-sum <col>` spelling still works | Same. `-steps` (sliding windows) is rejected rather than ignored |
| `group <bin> -count` | Emits `allCount` column when flag given | Same |
| `merge <path>` | Binary merge on `(Chrom, Pos)` when both ordered; concat otherwise | N-way merge with dictionary-style tagging |
| `sort` (no args) | **Global** external merge sort with spill | Not supported — gornew extension |
| `sort <bin\|CHROM\|GENOME>` | Window-local sort; GENOME uses the global spill sort. `-c col[:r\|:n\|:rn]` tie-breaks at equal positions | Same. gornew rejects less: a late row still ahead of everything emitted is sorted in rather than erroring |
| `write <path>` | Terminal: no rows emitted downstream | Same |
| `write <path.gor>` | TSV with `#` header | Parity |
| `pgor <path>` | Per-chromosome partitioning; all downstream ops apply per-partition (as of follow-up #43) | Same |
| `partgor` on `.gord` | Macro over a nested `#{tags}` query, partitioned by tag bucket, with `-parts`/`-partsize`/`-partscale` and `-f` | Same. Partition boundaries differ (gornew balances by tag count) but the rows are identical; `-ff` and `-gordfolder` unsupported |
| `partgor` without `-dict` | Rejected | Rejected |

**Unimplemented old commands** — `join`, `leftjoin`, `atmax`, `replace`, `rename`, `distinct`, `varjoin`, `cmd`, ... ~107 total. All reachable programmatically via `CommandRegistryAdapter` + `OldAnalysisAdapter` (follow-up #44). None yet surfaced in the gornew parser/CLI.

### Scripts and macros

| Area | gornew | old gorpipe |
|---|---|---|
| `create <name> = <q>; ...` | Full support; materialises each CREATE to a temp `.gor` | Same; uses virtual relations and session result cache |
| `[name]` reference | Rewrites to the temp file path | Reads from session cache if available |
| Inline `<(...)` subquery | Parser rewrites to anonymous CREATE, closed by a plain `)` as old gorpipe closes it | Nested iterator, built by the command that takes it |
| Macro expansion | AST rewriter (`LogicalPlan → LogicalPlan`) | Text-based rewriter (query string → query string) |
| PGOR macro | Real per-chromosome partitioning (follow-up #43) | Same behaviour |
| PARTGOR macro | Works on `.gord` files (follow-up #45) | Same; broader tag-bucket support |
| DEF aliases | Not supported | Supported (`DEF alias = expression`) |
| `#varname#` variables | Not supported | Supported (session variable expansion) |

### File formats

| Format | gornew | old gorpipe |
|---|---|---|
| `.gor` (plain TSV) | Native `GorFileDataSource`; reads via `Files.newBufferedReader` | `PluggableGorDriver` |
| `.tsv` | Routed to `GorFileDataSource` | Some handlers support it, others not |
| `.gorz` with BGZF magic (`1f 8b 08 04`) | Native `GorzFileDataSource` via HTSJDK `BlockCompressedInputStream` | Not recognised — old `.gorz` is proprietary |
| `.gorz` with proprietary GORZ framing | Falls through to `PluggableGorDriver` (old engine handles it) | Native support |
| `.gorz` write output | GORZ, via the old engine's own `GorZipLexOutputStream` | Same format — the two engines can now exchange `.gorz` |
| `.gorz.gori` index | `GoriIndex` parses the index; seek integration is scaffolded but not wired into the reader yet (follow-up #46) | Fully wired via `GorIndexedFileIterator` |
| `.parquet` / `.bam` / `.cram` / `.vcf` | Via adapter (old `SourceProvider`) | Native support |
| Files without `#` header | Accepted — first line treated as header | Some handlers require `#` prefix |

**Consequence**: both engines can now read each other's `.gorz` and plain `.gor` files. gornew writes GORZ framing through the old engine's writer; old-gorpipe-written `.gorz` still goes through the adapter rather than gornew's native BGZF reader, which now only serves BGZF files from other tools. Types are not carried on `.gorz` output in either engine — the format has no `##types` line.

### Types and schema

| Area | gornew | old gorpipe |
|---|---|---|
| Column types | Explicit `DataType` enum: STRING, INT, LONG, DOUBLE, BOOLEAN | Strings everywhere at row level; types inferred per-expression |
| Pos column type | Always INT by convention (adapter applies this automatically) | String-typed but coerced numerically |
| Schema propagation | Immutable `Schema` records flow through the plan | `RowHeader` mutable, set by `setRowHeader` |
| Types header in `.gor` | Read and written: `NativeSchemaInference` parses `##types`, `WriteExec` and the CREATE cache emit it | Read `##types` pragma if present |

### Execution model

| Area | gornew | old gorpipe |
|---|---|---|
| Row processing | Columnar batches (`RecordBatch` with typed `ColumnVector`s) | Row-at-a-time (`Row` objects via `Iterator<Row>`) |
| Iterator model | `Iterator<RecordBatch>` that `extends AutoCloseable` | `GenomicIterator` with `hasNext`/`next` + explicit `close` |
| Backpressure | Bounded queues between parallel stages | `reportWantsNoMore` propagated up the chain |
| Plan optimisation | Rule-based optimiser over logical plan (predicate + projection pushdown) | Direct physical execution; some pushdown via `pushdown*` on iterators |
| Logical / physical split | Yes — Grove-style | No — one representation |
| EXPLAIN | Pretty-printed tree for logical (pre-opt + optimised) and physical plans | Debug logging only |
| Thread model | `ExecutorService` fixed pool (size = `--parallelism`); named daemon threads | `GorParallelQueryHandler` with its own scheduler |
| Parallel partition drain | Bounded queue per partition; consumer drains in partition order | Custom merge iterator (`RangeMergeIterator`, `MergeIterator`) |

### Output formatting

| Area | gornew | old gorpipe |
|---|---|---|
| TSV output | `\t`-separated, `\n`-terminated; stdout sink | Same |
| Header line | Prefixed with `#` | Same |
| Empty numeric fields | Empty string (null) | Empty string |
| Floating-point formatting | `Double.toString(...)` (e.g. `100.0`) | Same for doubles |
| Integer formatting | No decimal (e.g. `100`) | Same |

### Session and context

| Area | gornew | old gorpipe |
|---|---|---|
| Session object | Minimal `ExecutionContext` + `SimpleContext`; optional `OldSessionBridge` for adapter calls | Full `GorSession` + `GorContext` + `ProjectContext` + `SystemContext` |
| Auth | Not handled — access delegated to adapters | Rich auth via `auth` module (JWT, OAuth, platform roles) |
| File cache | Inherited transparently when reading via adapter (old `FileCache` active) | First-class per-session |
| Result cache for CREATE | Not implemented — each CREATE re-materialises per script run | Content-addressed cache reused across sessions |
| Stats / event logger | Not wired | `StatsCollector` + `EventLogger` |
| Project root resolution | CLI flag `--project <dir>`, defaults to CWD | Env-var / marker-file discovery + config file |

### Parser and CLI

| Area | gornew | old gorpipe |
|---|---|---|
| Grammar | Hand-written recursive descent; GOR-pipe subset only | ANTLR4 with full `GorScript.g4` grammar |
| Source commands accepted | `gor`, `pgor`, `partgor` | All source commands (`sql`, `gorsql`, `norsql`, `parallel`, ...) |
| Error messages | Simple (token position + expected type) | Detailed with query-context snippets |
| CLI binary | `gornew` (standalone in `gornew` module) | `gorpipe`, `gor`, `gorshell`, `jessica`, `gormanager`, `gortool` (in `gorscripts`) |
| CLI flags | `--project`, `--parallelism`, `--explain` | `-p`, `-f`, `-ff`, `-s`, ... extensive |

### Cache and persistence

| Area | gornew | old gorpipe |
|---|---|---|
| File cache (on-disk LRU for S3/HTTP bytes) | Inherited from adapter path | Native to session |
| Result cache (CREATE outputs hashed and reused) | Not implemented | Implemented |
| Auth cache | N/A | Caffeine in-memory TTL |

### Error handling

| Area | gornew | old gorpipe |
|---|---|---|
| Exception hierarchy | Reuses `org.gorpipe.exceptions.*` from base module | Same |
| Error reporting | SLF4J + MDC `gornewQueryId`, plus stderr on failure | Custom "Data Error" / "Parsing Error" sections |

### Summary of PASS/FAIL parity against old gorpipe

As of the last regression sweep, **7/7 representative queries** across slices 1–8 + follow-ups are byte-for-byte identical to old gorpipe output:

- `gor x | top 2`
- `gor x | where Chrom = 'chr1'`
- `gor x | calc PosPlus Pos + 1`
- `gor x | group 1000`
- `create foo = gor x | top 2; gor [foo]`
- `pgor x`
- `pgor x | top 2` (per-partition after follow-up #43)

Queries that are expected to diverge and should not be parity-tested:

- `gor x | where Pos % 200 = 0` — use `mod(Pos, 200)` for old gorpipe.
- Anything using old-only syntax that gornew still lacks (`-steps`, `-ff`).
- `.gorz` written by one engine and read by the other (format mismatch).

---

## Slice 14 — GORI seek wired into GorzFileDataSource

Native chromosome-level seek for BGZF `.gorz` files using `.gorz.gori` index files.

**`GorzFileDataSource` — per-chromosome seek partitions**
- Constructor probes for a `.gorz.gori` companion; loads it via `GoriIndex.load(path)` if present.
- `partitions()`: when GORI present, returns one `SeekPartition` per chromosome; VFP=0 entries correctly skip the header line before reading data.
- `SeekPartition.scan()`: opens a fresh `BlockCompressedInputStream`, calls `bcis.seek(vfp)` to jump to the chromosome's BGZF virtual file pointer, yields only rows for the target chromosome via `SeekBatchIterator`.
- `SeekBatchIterator`: columnar batch reader with per-constructor field allocation; stops at chromosome boundary without scanning the rest of the file.
- Fallback (no `.gori`): delegates to `TsvFileDataSource` wrapping a `BlockCompressedInputStream` for single-pass sequential reads.

**`PartitionedGenomicDataSource` — native GORZ fast path**
- Added `tryNativeGorz(String path)` helper: checks for non-URL path, `.gorz` extension, BGZF magic bytes, and `.gori` companion. Returns a `GorzFileDataSource` when all conditions met; null otherwise.
- `partitions()` delegates to `nativeGorz.partitions()` when available; otherwise falls back to `ChromPartition` via `PluggableGorDriver`.

**Verification**
- 4 unit tests in `GorzSeekTest`: single-partition fallback, per-chromosome partition count, chr-specific seek reads only target rows, VFP=0 regression test.

---

## Slice 15 — NOR context as first-class source command

`nor <path>` is a first-class parser source command that forces `genomicOrdered = false`.

**`NorFileDataSource`**
- Decorator wrapping any `DataSource`; overrides `schema()` to return a new `Schema(fields, false)`.
- Delegates `partitions()` to the underlying source unchanged.

**`QueryParser`**
- `nor` added to source command detection alongside `gor`, `pgor`, `partgor`.
- Source assignment wraps the opened source in `NorFileDataSource` for `nor` commands.

**Verification**
- 3 unit tests in `NorContextTest`: schema forced to non-ordered, rows preserved through wrapper, `Join` on NOR input throws at plan time.

---

## Slice 16 — `##types` pragma round-trip

Explicit type annotations in `.gor` files so written files can be read back with full type fidelity.

**`NativeSchemaInference.SchemaResult`**
- `readSchema(BufferedReader)` now returns `SchemaResult(Schema schema, int headerLines)`.
- Uses `mark(65536)` / `reset()` to peek at the second line; if it starts with `##types:`, parses codes (`S` STRING, `I` INT, `L` LONG, `D` DOUBLE, `B` BOOLEAN) and applies them, returning `headerLines=2`. Otherwise resets and returns `headerLines=1`.

**`TsvFileDataSource`** — `headerLines` field and new overloads; inner `It` class uses `headersLeft` counter loop instead of boolean flag.

**`GorFileDataSource`, `GorzFileDataSource`, `ScriptExecutor`** — updated to use `SchemaResult` and pass `headerLines` to `TsvFileDataSource`.

**`WriteExec.writeHeader()`** — emits `##types:S,I,D,...` line after the column-name header. `typeCode(DataType)` helper maps all five types. BGZF write path also gets the types pragma.

**Verification**
- 3 new tests in `NativeReaderTest` (types line parsing, no-types line reset, `.gor` file round-trip).
- 3 tests in `TypesPragmaTest` (WriteExec emits pragma, round-trip preserves all types, code mapping for S/I/L/D/B).

---

## Slice 17 — Security-context passthrough into `GorSession.currentSession`

Threads the security context from `ExecutionContext` to `GorSession.currentSession` so adapter-routed drivers (S3, Azure, etc.) pick up credentials through the existing thread-local.

The first cut of this slice passed a `GorAuth` around. That could never work: `GorAuth` is a server-side factory that turns a session key into `GorAuthInfo`, and it never reaches a `SourceReference`. What the drivers read is the security-context string that `DriverBackedFileReader` stamps onto every `SourceReference` it builds — the same string the old CLI takes as `--securityContext`. The code-review pass corrected the slice to carry that instead.

**`ExecutionContext`** — `default String securityContext()` returning `""`.

**`SimpleContext`** — `securityContext` field with `setSecurityContext(String)`. `open(String path)` routes through `bridge.openDataSourceWithSecurityContext()` when one is set.

**`OldSessionBridge`**
- `tryNativeSource(String resolved)` — private helper extracting native-path detection (avoids duplication).
- `buildSession(String requestId, String securityContext)` — builds a `GorSession` and `init`s it with a `ProjectContext` rooted at the project root whose `FileReader` carries the security context, plus a minimal `SystemContext` and a `GorSessionCache`.
- `setCurrentSession(GorSession)` / `clearCurrentSession()` — thread-local management.
- `openDataSourceWithSecurityContext(String, String)` — tries native paths first (no session needed); for adapter-routed paths, installs the session explicitly before delegating to `openDataSource()` and restores the previous session in `finally`.

**Verification**
- 5 tests in `AuthPassthroughTest`: security-context storage, `buildSession` initialises the `ProjectContext`, the security context reaches the `FileReader`, `setCurrentSession`/`clearCurrentSession` round-trip, and an outer session survives an open.

---

## Post-review fixes

A full code review of the branch turned up 15 defects. Each was fixed with a regression test written first; the suite went from 97 to 143 gornew tests.

**Readers**
- `splitTsv` in `TsvFileDataSource` and `GorzFileDataSource` ran off the end of a line with fewer tabs than the header declared, throwing `StringIndexOutOfBoundsException` mid-scan. Ragged rows now pad to empty and read back as null.
- Blank lines are skipped instead of emitting all-null rows, and no longer cut a `.gorz` seek partition short.
- `GorzFileDataSource` skipped exactly one header line at VFP 0, ignoring `headerLines`. Since `WriteExec` emits a `##types` pragma, the pragma parsed as a data row, failed the chromosome match, and dropped the entire first chromosome of any `.gorz` the engine had written.

**Parallel drain (`ScanExec`, `PartitionedPlanExec`)**
- A failing producer queued a bare POISON sentinel and returned normally, so the consumer's `future.get()` returned without throwing and the loop blocked forever on a queue with no producer. The failure now travels in the marker and is rethrown with its cause.
- The terminal marker was offered once and dropped when the queue was full, hanging the consumer at the end of a partition. It now retries until delivered or closed.

**Optimiser**
- `ProjectionPushdownRule` matched column names case-sensitively while `Schema.indexOf` does not, so `select chrom,pos` against a `#Chrom Pos` header pruned every column.
- `collectCols` never descended into function arguments, so `where len(Ref) = 1 | select Chrom,Pos` pruned `Ref` while the predicate still read it.

**Sources and adapters**
- A `.gord` entry read only `partitions().get(0)`, so `partgor` silently dropped every chromosome but the first of every entry.
- `RangeBoundedDataSource` fell back to `pos = 0` when the projection pruned Chrom/Pos, dropping every row for a range with a non-zero start. It now appends the columns it needs and trims them off the output.
- `OldGenomicIteratorDataSource` parsed numeric cells unguarded and never set the null bitmap, so an empty cell threw where the native reader returns null.

**Operators**
- `VarJoinExec` and `AtExtremaExec` emitted every non-INT column as a `StringColumn` regardless of schema and never marked missing values null. Both now build batches through a shared `RowBatchBuilder`.
- `VarJoinExec` buffered right rows from chromosomes the left stream had already passed before expiring them, growing the window without bound. They are skipped as they are read.
- `SortExec` spilled rows as unescaped tab-joined text, so a value holding a tab or newline shifted every later column on read-back and null was indistinguishable from empty; the k-way merge was also unstable where the in-memory path was stable, and the comparator NPE'd on a null key.

**Cache and comparison**
- The CREATE cache file carried no `##types` pragma, so a cache hit re-inferred every column as STRING while a cache miss used the planned schema — the same CREATE gave a DOUBLE column on one run and a STRING column on the next. It was also written in place, so a crash left a truncated file that later runs treated as a valid hit; it is now written to a temp file and renamed.
- `CompareExpr` fell back to `String.compareTo` unless both operands were numeric, so `where Depth > 5` on a `.gor` with no `##types` compared `"10"` to `"5"` lexicographically.

---

## Old-gorpipe compatibility work

Four commands were brought to old-gorpipe compatibility on request: `gorz`, `sort`, `group` and `partgor`.

**`.gorz`** — gornew wrote BGZF via HTSJDK, which old gorpipe does not recognise, so neither engine could read the other's compressed output. The format already had a Java implementation in `model`, so `WriteExec` now writes through `GorZipLexOutputStream` rather than reimplementing the framing. A GORZ file carries one tab-separated header line with no leading `#` and no `##types` pragma — everything after the header is a block keyed on the chrom and pos of its last row, so a pragma would be framed as data and corrupt the file. `.gz` stays block-gzip; the native BGZF reader stays for BGZF files from other tools.

**`sort`** — now takes `sort <binSize|CHROM|GENOME> [-c cols]`. `SortExec` gained a streaming windowed mode; GENOME keeps the external merge sort. The sort key matches `Row.advancedCompare`: (chrom, pos), then the `-c` columns as tie-breakers at equal positions, then the remaining columns as text. Out-of-order chromosomes and rows arriving below a released position are rejected. The rejection boundary is more forgiving than old's bin-based one — gornew accepts everything old accepts and rejects less.

**`group`** — full old flag surface: `-gc -ic -fc -sc/-ac -len -s` plus `-count -cdist -min -med -max -dis -set -lis -avg -std -sum`. Output column order matches old exactly. `GroupWindowExec` now groups by (bin, `-gc` values). `api.LongColumn` was added so integer aggregates render as `25` rather than `25.0`. `-steps` is rejected rather than silently ignored.

**`partgor`** — now a macro rather than a source: `GordDictionary` parses the dictionary, `TagPartitioner` groups tags by bucket for `-parts`/`-partsize`/`-partscale`, and `PartGorExpansion` rewrites the statement into a CREATE per partition plus a merge. Sources accept `-f` to filter a dictionary by tag. Partition boundaries differ from old gorpipe's sizing heuristic, which changes parallelism but not the rows. `-ff` and `-gordfolder` are unsupported.

---

## Pluggable row model

The in-memory row representation is a per-query choice, so models can be compared for performance. Three are wanted: the heap column vectors gornew has always used, Apache Arrow, and old gorpipe's row model. Operators are written once; the model decides how batches are built and how their memory is managed.

**The seam**

- `RecordBatch` is an interface and is `AutoCloseable`. Not every model keeps its data on the Java heap — Arrow buffers are off-heap and reference counted — so a batch needs an explicit release.
- `RowModel` is the factory: `newBuilder` for building a batch value by value, `wrap` for vectors that already exist, `derive` for a batch that shares a parent's vectors and takes ownership of it.
- `RowModels` is the registry `--row-model` resolves against. Models register when their module is on the classpath, so a build without Arrow offers fewer names rather than failing to start.
- `ExecutionContext.rowModel()` carries the choice; `Partition.scan(projection, model)` carries it into the sources.

**Ownership**

`CloseableBatchIterator.next()` transfers ownership to its caller. An operator either copies what it needs and closes the input, or returns a batch that closes the input as part of its own `close()` — that is what `derive` is for, and it is what stops an operator freeing buffers its own output still points at. `close()` is idempotent, and closing a batch invalidates every `ColumnVector` taken from it.

Under the heap model `close()` does nothing, so a missed release is invisible until Arrow, where it is a leak. `TrackingRowModel` and `BatchOwnershipTest` make the contract testable now: run a query, then assert no batch is still open. That detector found ten real leaks that reading the code had not — GROUP and both SORT paths, the MERGE and JOIN cursors, ATMAX's row cursor, WRITE on both output paths, and VARJOIN's window.

VARJOIN's window is the one that changed shape rather than just gaining a `close()`. It held `(batch, row)` pairs, which pins a whole batch for as long as any one of its rows is still in the window. It now holds rows extracted at buffer time, so the window costs what its rows cost rather than what their batches cost.

**The Arrow model**

`org.gorpipe.gornew.arrow.ArrowRowModel` builds batches straight into Arrow vectors — `VarCharVector`, `IntVector`, `BigIntVector`, `Float8Vector`, `BitVector` — with `ArrowColumns` reading them in place through the `ColumnVector` interface.

Every buffer comes from the model's own `RootAllocator`, created per query and closed with the `ExecutionContext`. `RowModels` therefore registers a factory rather than a singleton, so each query gets its own allocator. Arrow refuses to close an allocator while anything it handed out is outstanding, which makes it a second, independent leak check: a missed release fails the query instead of leaking quietly.

`wrap()` means "these vectors are mine now" — Arrow vectors are adopted, anything else is copied in. `derive()` borrows the columns already in Arrow (they belong to the parent, which the derived batch releases on close) and converts only the foreign ones, so an expression result added as a column costs one column copy rather than a whole batch. A batch never mixes Arrow columns with heap ones, except one read from text, which keeps its lines and lays a column out as an Arrow vector only when something reads it as one.

Arrow reaches into `java.nio` for its off-heap buffers, so both the test tasks and the `gornew` start script pass `--add-opens=java.base/java.nio=ALL-UNNAMED`. Without it `--row-model arrow` cannot initialise.

`ArrowRowModelTest` runs each of eleven queries under both models and requires identical output plus zero allocated bytes afterwards. The same comparison through the built CLI is byte-identical.

Arrow's allocator immediately found a leak the heap-side detector had missed: `SelectionExec` dropped a batch whose every row failed the predicate without releasing it. `BatchOwnershipTest` had no case where a filter emptied a batch, so nothing had caught it — a reminder that the tracking model only proves what the queries exercise.

**Status**

The seam, the heap model and the Arrow model are done, with every source and operator routed and releasing what it is handed. The old-row model, and the benchmark harness that runs one query across all three, are not built yet.

---

## Final Totals

- **gornew**: 233 unit tests + 4 integration tests — all green.
- **gornew-adapters-scala**: 6 unit tests — all green.
- **Regression parity**: 7/7 sample queries byte-identical to old gorpipe, including the previously-divergent `pgor x | top 2`.

### Module layout

```
gornew/                     Java-only core engine
  api/                      DataType, Schema, ColumnVector, RecordBatch, DataSource, ExecutionContext, capability markers
  logical/                  LogicalPlan + operators + LogicalExpr hierarchy + rewriter
  physical/                 PhysicalPlan + operators + PhysicalExpr + ParallelDrainIterator
  optimizer/                Optimizer + PredicatePushdownRule + ProjectionPushdownRule
  parser/                   Tokenizer + QueryParser (hand-written recursive descent)
  planner/                  QueryPlanner
  execution/                SimpleContext, StdoutSink, QueryIdMdc
  dataframe/                DataFrame fluent builder
  script/                   Statement, Script, ScriptParser, ScriptExecutor, ScriptContext, PgorExpansion
  macros/                   Macro, MacroRegistry
  functions/                GorFunction, FunctionRegistry + upper/lower/len/substr
  adapters/                 OldGenomicIteratorDataSource, OldSessionBridge, PartitionedGenomicDataSource,
                            ChromBoundedIterator, GordDictionaryDataSource
  sources/                  MemoryDataSource, TsvFileDataSource, GorFileDataSource, GorzFileDataSource,
                            NorFileDataSource, NativeSchemaInference, StandardChromosomes,
                            SinglePartitionDataSource, GoriIndex
  cli/                      GornewCli (picocli)

gornew-adapters-scala/      One-file Scala bridge module
  scalabridge/              OldAnalysisAdapter.scala, CommandRegistryAdapter.scala
```

### Build & run

```bash
./gradlew :gornew:build :gornew:installDist
./gornew/build/install/gornew/bin/gornew --project /path/to/project "<query>"
```

### Parity-check any query

```
/gor-parity <query>
```

Runs the query through old `gorpipe` and new `gornew` and byte-diffs the outputs. See `.claude/skills/gor-parity/SKILL.md`.
