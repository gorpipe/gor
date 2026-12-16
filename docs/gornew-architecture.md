# gornew Architecture

**Branch:** new-gor  
**Date:** 2026-05-25

---

## Overview

`gornew` is a Grove-style columnar query engine for GOR (Genomic Ordered Relational) data, built
as a sibling Gradle module alongside the existing `gorpipe` engine. Three goals:

1. **Drop-in replacement** — existing GOR scripts run unchanged.
2. **Native columnar execution** — batch-oriented `RecordBatch` pipeline replacing row-at-a-time.
3. **Extension point** — statistics-based optimizer, vectorized expressions, and range-seek
   pushdown that old gorpipe cannot support.

For the old gorpipe architecture see `docs/architecture.md`.

---

## Gradle Modules

```
gornew/                   Pure-Java core engine (Java 17)
gornew-oldgor/            Bridge to old gorpipe's command registry (Java, calling old gorpipe's Scala API)
```

`gornew-oldgor` depends on `gornew` and on the old engine's `gortools` module.
`gornew` has no dependency on `gortools` — the bridge is one-way.

---

## Layer Diagram

```
┌──────────────────────────────────────────────────────────────────────┐
│  CLI  (GornewCli / picocli)                                          │
└────────────────────────────┬─────────────────────────────────────────┘
                             │
┌────────────────────────────▼─────────────────────────────────────────┐
│  Script layer  (ScriptParser → ScriptExecutor)                       │
│    DEF expansion · CREATE materialisation · inline <(...) subqueries │
│    #var# substitution · SHA-256 result cache · PgorExpansion         │
└────────────────────────────┬─────────────────────────────────────────┘
                             │  one logical plan per statement
┌────────────────────────────▼─────────────────────────────────────────┐
│  Parser  (Tokenizer → QueryParser)                                   │
│    hand-written recursive descent · produces LogicalPlan tree        │
└────────────────────────────┬─────────────────────────────────────────┘
                             │
┌────────────────────────────▼─────────────────────────────────────────┐
│  Logical Plan  (sealed LogicalPlan hierarchy)                        │
│    Scan · Selection · Projection · Calc · GroupWindow · Limit        │
│    Join · LeftJoin · VarJoin · AtExtrema · Merge · Sort · Write      │
│    OldCommand  (placeholder for non-native commands)                 │
└────────────────────────────┬─────────────────────────────────────────┘
                             │
┌────────────────────────────▼─────────────────────────────────────────┐
│  Optimizer  (rule-based, LogicalPlan → LogicalPlan)                  │
│    PredicatePushdownRule · ProjectionPushdownRule                    │
└────────────────────────────┬─────────────────────────────────────────┘
                             │
┌────────────────────────────▼─────────────────────────────────────────┐
│  Query Planner  (LogicalPlan → PhysicalPlan)                         │
│    QueryPlanner (Java, native operators only)                        │
│    BridgedQueryPlanner (bridge — adds OldCommand → OldAnalysisAdapter)│
└────────────────────────────┬─────────────────────────────────────────┘
                             │
┌────────────────────────────▼─────────────────────────────────────────┐
│  Physical Plan  (PhysicalPlan hierarchy + PhysicalExpr)              │
│    ScanExec · SelectionExec · ProjectionExec · CalcExec              │
│    GroupWindowExec · LimitExec · MergeExec · SortExec · WriteExec    │
│    JoinExec · VarJoinExec · AtExtremaExec                            │
│    PartitionedPlanExec  (parallel merge over per-chromosome plans)   │
│    OldAnalysisAdapter   (bridge — wraps old-engine Analysis step)    │
└────────────────────────────┬─────────────────────────────────────────┘
                             │  CloseableBatchIterator<RecordBatch>
┌────────────────────────────▼─────────────────────────────────────────┐
│  Data Sources                                                        │
│  Native:   GorFileDataSource · GorzFileDataSource · TsvFileDataSource│
│            NorFileDataSource · MemoryDataSource                      │
│  Adapter:  OldGenomicIteratorDataSource (via OldSessionBridge)       │
│            PartitionedGenomicDataSource · GordDictionaryDataSource   │
│  Support:  NativeSchemaInference · GoriIndex · StandardChromosomes   │
└──────────────────────────────────────────────────────────────────────┘
```

---

## API Layer (`api/`)

Everything else is built on these interfaces and value types. Nothing in `api/` imports any
other `gornew` package.

| Type | Role |
|---|---|
| `DataType` | Enum: STRING, INT, LONG, DOUBLE, BOOLEAN |
| `Field` | Immutable `(name, DataType)` pair |
| `Schema` | Ordered list of Fields + `genomicOrdered` flag. A projection stays genomic when it keeps columns 1 and 2 first, whatever their names |
| `Partition` | Named chromosome slice with optional range |
| `RecordBatch` | Column-major batch (array of `ColumnVector`) |
| `ColumnVector` | Abstract; concrete subtypes: `StringColumn`, `IntColumn`, `DoubleColumn`, `BooleanColumn` |
| `NullBitmap` | Per-column null presence bitmap |
| `DataSource` | `schema()` + `partitions()` + optional `preferredBatchSize()` |
| `SeekableDataSource` | `DataSource` + `scan(Partition)` overload that accepts a BGZF virtual file pointer |
| `ExecutionContext` | `projectRoot()`, `parallelism()`, `queryId()`, `open(path)`, `auth()` |
| `CloseableBatchIterator` | `Iterator<RecordBatch>` + `AutoCloseable` |
| Capability markers | `SupportsFilterPushdown`, `SupportsProjectionPushdown`, `SupportsLimitPushdown`, `SupportsRangePushdown` |

Capability markers are plain interfaces on `DataSource` implementations. The optimizer and planner
use `instanceof` checks — no registration or configuration required.

---

## Data Sources (`sources/` + `adapters/`)

### Native sources (`sources/`)

Read data directly without invoking the old gorpipe engine.

| Class | Format |
|---|---|
| `GorFileDataSource` | Plain `.gor` / `.tsv` text; delegates to `TsvFileDataSource` |
| `GorzFileDataSource` | BGZF-compressed `.gorz`; per-chromosome seek via `.gori` index |
| `GorzNativeDataSource` | `.gorz` in old gorpipe's format, one compressed block per line keyed by its last row; a range bisects on the keys and skips blocks it cannot hold, and one over a chromosome the file does not hold inflates none (a block holds one chromosome, as the writer flushes on a change). Inflating is most of a scan's cost, so blocks are inflated on a shared pool several at a time (`gornew.gorz.inflateThreads`, half the processors, 2..8) and parsed in file order: one thread reads block lines and submits copies of their payloads, and the parser waits on them in order, two per pool thread ahead. The first block is inflated on the caller's thread and reading ahead starts with the second, so a one-block lookup starts no thread. The pool's tasks never wait, so scans sharing it cannot deadlock |
| `TsvFileDataSource` | Generic tab-delimited reader; supports multi-line headers (`##types`). A range (`-p`, a PGOR partition) bisects the file by its chromosome and position (`LineSeek`), in the text order of chromosome names that old gorpipe's seek and GORZ writer take a file to be in, and reads until the range ends. Before the range's chromosome is reached, a row whose chromosome sorts first is passed over — the bisection may land a line or two early — and one that sorts after ends the scan: the file holds none of it. A PGOR partition for a chromosome the file does not hold so reads a line or two, where it used to read on to the end of the file |
| `NorFileDataSource` | Decorator over any `DataSource`; forces `schema.genomicOrdered = false`. `nor [-h] <file>` of a local `.gor`, `.tsv`, `.txt` or `.nor` file is read by `GorFileDataSource`, the header as old gorpipe reads it: with `-h` the first line after any `##` lines, `#` or not; without, a first line with no `#` is a row and the columns are `col1`, `col2`, … (`GorFileDataSource.headerless`). Another option, an empty file or header, or a row first after `##` lines is read by old gorpipe. Like every text file gornew reads itself, a row is made to fit the header: a blank line is passed over, a row with fewer cells is given empty ones and cells past the header's are dropped, where old gorpipe passes the line on as it is. The shape of a row shows only as it is read, so it cannot be routed to old gorpipe |
| `CellValues` | How a cell's text reads as a value, in one place. Typed columns: an INT or LONG reads its text as a long, a decimal rendering of a whole number such as `42.0` accepted and a fraction, text that is no number, or a number past the type's range an error, never a different number (a column read as a number has its type worked out from its first rows, a `##types` line only hinting, so a value past the type is one after those rows, and fails as in old gorpipe); a BOOLEAN is true when the text is `true`, case ignored. Every row model reads text into a typed column through these, whether a cell is written alone or arrives in a whole line; a model's digit loop hands anything past 18 digits to the rule. Old gorpipe reads a cell as a number differently command by command, and each has its rule here: GROUP and GRANNO pass over a cell with no number (`forAggregate`, its `colAsDouble`), SORT `:n` sorts one as 0 and an empty one last (`forNumericSort`), ATMAX, ATMIN and MERGE `-c` fail on one (`orFail`). `CellReadingAcrossModelsTest` writes awkward cells into every type, in every model, by cell and by line, and checks every reading against the others and the rules |
| `BlockText` | Reads text as bytes, a line at a time, and splits rows on tabs where they lie. Text that is not UTF-8 is read as old gorpipe reads it: each malformed sequence is U+FFFD, the JDK decoder's reading. A `.gor`/`.tsv`/`.nor` line is checked as its end is looked for, so all-ASCII text pays nothing more; a `.gorz` block is checked once inflated, as its file's lines are compressed bytes. A line or block that is not well-formed is re-encoded through the decoder; any reading of a file's first lines (header, NOR detection, MAP's header) is lenient too, where the JDK's buffered reader fails |
| `MemoryDataSource` | In-memory list of `RecordBatch`; used in tests |
| `SinglePartitionDataSource` | Wraps one `Partition`; produced by `PgorExpansion` per chromosome |
| `NativeSchemaInference` | Reads `.gor`/`.tsv` headers; parses `##types` pragma (a hint, see Real types); returns `SchemaResult(schema, headerLines)`. A `.gor`/`.gorz` file (and an old gorpipe iterator) is genomic by position: column 1 is the chromosome and column 2 the position (INT) whatever the header calls them, as old gorpipe reads it — `#chr start end Name` groups, sorts, merges and joins like `#Chrom Pos ...`. A `.tsv` file is genomic only when its header names them Chrom (or Chr) and Pos |
| `GoriIndex` | Loads `.gorz.gori` index files; maps chromosome names to BGZF virtual file pointers |
| `StandardChromosomes` | Canonical ordered GOR chromosome list (chr1–22, X, Y, M, ...) |

### Adapter sources (`adapters/`)

Bridge old gorpipe's `GenomicIterator` API into the new-engine `DataSource`.

| Class | Role |
|---|---|
| `OldSessionBridge` | Entry point. `openDataSource(path)` tries native sources first; falls back to `PluggableGorDriver`. `openDataSourceWithAuth(path, auth)` injects `GorAuth` into `GorSession` thread-local before adapter access. |
| `OldGenomicIteratorDataSource` | Wraps a `GenomicIterator` as a `DataSource`; pulls rows one-at-a-time into `RecordBatch` |
| `PartitionedGenomicDataSource` | Enumerates per-chromosome partitions for PGOR/PARTGOR. A local file gornew reads itself with range pushdown (`.gor`, `.gorz`, `.arrow`) is split over that reader, each partition one chromosome bounded by `RangeBoundedDataSource`; other sources go through old gorpipe's seekable iterator; `tryNativeGorz()` short-circuits to native `GorzFileDataSource` for BGZF files with a `.gori` companion |
| `GordDictionaryDataSource` | Reads `.gord` dictionary files for PARTGOR; maps tags/buckets to partitions |
| `OldQueryDataSource` | A GOR or NOR source old gorpipe reads (`PipeInstance`), with a fresh old iterator for each scan, since a source is scanned once to infer its types and again for its rows; NOR rows without old gorpipe's ChromNOR and PosNOR |
| `ChromBoundedIterator` | Post-filter wrapper that stops a `GenomicIterator` at a chromosome boundary |
| `RangeBoundedDataSource` | Wraps a `DataSource` and clips output to a genomic range |

### Source selection decision tree

```
open(path)
  ├─ URL (contains "://") ──────────────────────────────────┐
  ├─ local .gor / .tsv  ──► GorFileDataSource               │
  ├─ local .gorz + BGZF magic  ──► GorzFileDataSource       │
  ├─ local .gorz, old gorpipe's format ──► GorzNativeDataSource
  └─ everything else  ─────────────────────────────────────►┤
                                                             ▼
                                               PluggableGorDriver
                                                             │
                                             OldGenomicIteratorDataSource
```

BGZF detection reads four magic bytes (`0x1f 0x8b 0x08 0x04`) from the file before committing to
the native path; a `.gorz` in old gorpipe's own format is read by `GorzNativeDataSource`, unless
its columns are encoded against a lookup table, which falls through to the old driver.

A GOR or NOR source is read natively only when it names one file, not a dictionary, with no
option but `-p`, and, for NOR, a file whose first line is a `#` header. Anything else —
`.gord`/`.nord` dictionaries (whose rows old gorpipe tags with a Source column), several files,
`-s`, `-f`, `-ff`, `-fs`, NOR's `-h`, a NOR file whose first line is data (old gorpipe names its
columns col1, col2, ...) — is read by old gorpipe through `OldQueryDataSource`.

A command run on old gorpipe is handed the file each CREATE it names was written to, inline
`<(...)` queries included: old gorpipe's session knows nothing of gornew's CREATEs. A CREATE whose
rows are not in genomic order is written as `.tsv`, so old gorpipe does not read it as GOR.

`gorrows -p chr:start-stop [-step n] [-segment s]` and `norrows n [-offset o] [-step s]` open no
file: the parser makes their rows with `sources/CountingRowsDataSource`, columns and counting as
old gorpipe's.

---

## Logical Plan (`logical/`)

`LogicalPlan` is a `sealed interface`. All nodes are records or immutable classes.
Every node implements `schema()` (lazily derived from children + operator semantics)
and `children()`.

### Source node

| Node | Meaning |
|---|---|
| `Scan` | Read from a `DataSource`; carries pushed-down projection, predicate, and limit |

### Single-input nodes

| Node | Meaning |
|---|---|
| `Selection` | Filter rows by a `LogicalExpr` predicate |
| `Projection` | Keep named columns; SELECT with an option (`-s`, `-t`, `-sort`, `-append`) runs on old gorpipe |
| `Calc` | Append a computed column, named as old gorpipe's header check names it: `\ / * + - ' $ ; ,` become `x`, and a name the input already has (in any case) is refused — or, with `gor.iterators.allowDuplicateColumns`, has `x` added until it is new. CALC of several columns, and CALCIFMISSING for the columns the input lacks, are one `Calc` per column; an expression reading a column the same step adds is old gorpipe's, as old gorpipe works every expression out against the input |
| `ThrowIf` | THROWIF: rows pass on untouched until one meets the condition, then the query fails with old gorpipe's `GorDataException` — `-m`'s message or `Gor throw on: <condition>`, the header and the row, `-retriable` marking it for a full retry. Reads only the condition's columns, so where columns nothing after it reads were dropped, the header and row of its failure hold the columns that reach it — old gorpipe's hold the whole row; filters are never moved across it |
| `MapLookup` | MAP of a local `.gor`, `.tsv`, `.txt` or `.nor` file, or a CREATE's, on genomic rows, with `-c` (one or more columns), `-m`, `-h`, `-n` and `-cis`, as old gorpipe's MapLookup answers it: the key is the `-c` cells joined by tabs (upper-cased with `-cis`), the file's header read as NOR reads it (`-h` or `-n` taking the first line whatever it starts with), a line with fewer cells than the key and the values passed over, and a key on several lines given each value joined by commas — or, for MULTIMAP (`multi`), a row for each of its lines in the file's order, as old gorpipe's MultiMapLookup gives them. The added columns are text whose type old gorpipe infers, so a step reading one as a number runs on old gorpipe. The file is read when the query first runs (`MapTable`), once, and shared by PGOR's per-chromosome plans. Left to old gorpipe: any other option, a nested query, NOR rows, a `-c` column named twice or that is not text, `-n` by number, and a file header whose names repeat (case ignored) or are not plain names. A value `-n` names past the end of a line that is long enough for the key is empty; old gorpipe fails on it |
| `InSet` | INSET of the files MAP reads natively, with `-c`, `-h`, `-cis`, `-not`, `-b` and `-e` (which has no effect on a set), as old gorpipe's MapLookup answers it asked for a set: a row is kept when its key, the `-c` cells joined by tabs, is the first cells of a line of the file — or, with `-not`, when it is not; with `-b` every row is kept and `inSet` (given x until new) added, 1 or 0, an integer as old gorpipe infers it. The file is read once into the same `MapTable` MAP uses, with no values. Left to old gorpipe as MAP is, and with `-m` or `-n` |
| `Split` | SPLIT on genomic rows, with `-s` and `-e`, as old gorpipe's ColumnSplit and MultiColumnSplit answer it: `-s` a regular expression (`,` by default). One column: a cell of one item leaves the row as it is, otherwise a row for each item, trimmed. Several: a row whose text does not hold `-s` as written goes on as it is, otherwise as many rows as the longest list, items untrimmed, a shorter list's missing items `-e`, items paired with the columns in the row's order. The split columns keep their type in the schema but are said to be of unknown type, as old gorpipe infers theirs again, so a step reading one as a number runs on old gorpipe. Left to old gorpipe: NOR rows, Chrom or Pos among the columns, a column that is not text or named twice, a `-s` holding a tab or that is not a valid pattern, a backslash, double quotes or braces in the arguments, and any other option |
| `Distinct` | DISTINCT, on genomic or NOR rows, as old gorpipe's DistinctRows answers it: rows of one chromosome and position, distinct by their whole text, in the order first seen — which is the input with its repeats dropped. NOR input is one position throughout. With any argument it is left to old gorpipe, which reports the error |
| `CsvSel` | CSVSEL with `-vs` or `-s`, `-gc`, `-u`, `-tag`, `-hide` and `-nopar` (which changes nothing but how old gorpipe works), on genomic rows, as old gorpipe's CsvSelAnalysis answers it: a position's rows grouped by their `-gc` cells, each row's `values` cell holding its `bucket`'s values; for each group, in the order of its cells joined by tabs as text, the selected tags' values in the selection's order, one cell, or with `-tag` a row a tag whose value `-hide` does not name. A bucket's last row in a group is the one read; a tag whose bucket has none is given `-u`'s text as written (`''` is a quote), padded to `-vs` with old gorpipe's digits. Without `-gc` every position with a row gives a row, of unknowns where none is in a selected bucket. The tag table is read while planning, from local text files or CREATEs. A compressed values cell (`zip::`) is inflated, as old gorpipe's InflateAnalysis does. A value is read from the `values` cell alone, where old gorpipe reads on into the cells after it: where that cell is too short, gornew fails and old gorpipe answers with the following cells' text — a departure only when `values` is not the last column. `-vcf`, `-dose`, `-threshold`, NOR rows, other sources, an output column named twice, Chrom or Pos in `-gc`, and a table old gorpipe would read otherwise (a tag in the bucket file twice, a selected tag it lacks, a line with no tab) run on old gorpipe |
| `RowNumber` | ROWNUM, with or without `-gc`, on genomic or NOR rows, as old gorpipe's RowNumAnalysis answers it: a column `rownum` counting the rows from 1, or each group's rows, a group being the rows whose `-gc` cells are the same text. A PGOR partition counts its own rows, as old gorpipe's partitions do. Any other argument, or a column it cannot find, is left to old gorpipe, which reports it |
| `Granno` | GRANNO by bin size, CHROM or GENOME, with `-gc`, `-ic`, `-fc`, `-ac`/`-sc`, `-len`, `-s` and every aggregate, on genomic rows. The added columns are named and typed as GROUP's; their values are old gorpipe's GRANNO's (RangeAggregate), which differ from GROUP's: a median is the middle value, not averaged; `-lis` lists the values read in input order (`4.0` for a `-fc` cell `4`); the standard deviation is the root of the variance as computed, not of its absolute value; `-set` and `-lis` keep values while they fit in `-len` characters. A column grouped by and aggregated is aggregated, as old gorpipe has it. Left to old gorpipe: NOR rows, `-range`, `-ordered`, `-h`, an option given twice, and whatever old gorpipe reports as an error |
| `Replace` | REPLACE: each named column given its expression's value, worked out from the row as it came in (so columns can swap), in the column's place and under its name, with the expression's type; planned as a CALC per column into a temporary column and a projection that puts each in its place |
| `Limit` | Stop after N rows: TOP, and FIRST, which is old gorpipe's TOP of one row by default; a FIRST with anything but a count is left to old gorpipe to reject |
| `GroupWindow` | Aggregate within a genomic bin window, as old gorpipe does: numbers pass over a cell old gorpipe reads no number from — empty, `NA`, a list such as `3,4`, `NaN` — reading the rest as its `colAsDouble` does (`CellValues.forAggregate`), text counts it as the empty string, a list keeps each cell as written and a list or set longer than `-len` is cut there and marked `...`; `-ordered`, `-steps` other than 1, `-notruncate` and a `-len` old gorpipe would refuse run on old gorpipe. `-h` is passed over: old gorpipe writes the input's header over the group rows, which no adapter can carry. GROUP of NOR rows, which takes no bin and groups them all, runs on old gorpipe. |
| `AtExtrema` | Emit row(s) with max/min column value within a window |
| `Sort` | Global external sort |
| `Write` | Runs on old gorpipe when it is on the classpath, so the file and its side files (`.meta`, index, link file) are old gorpipe's own; natively only a `.arrow` file, which old gorpipe does not write, and without old gorpipe one file with no options (no `.meta`, a `##types` line above the header). A query that does not finish leaves no file that reads as a whole one: the native write goes to a hidden `.partial` file beside the target and is moved into place at the end, so a file that was there stays as it was; old gorpipe's plain `write <file>` (`DiscardPartialWriteExec`) has the file and its `.meta` deleted when they changed while the query ran, as old gorpipe writes the target itself. Old gorpipe leaves what it got to |
| `OldCommand` | Placeholder for non-native commands; carries command name + raw arg string, and why gornew does not run it itself (`Why`): no native implementation, a form of a native command that is not native, asked for with `--as-old`, native typing that would answer differently, or types not known while parsing. Every step the parser hands to old gorpipe goes through one method and gives its reason; a plan prints it, and the bridge logs the command and reason at debug when it plans one, never the arguments, which may name files. The choice itself stays in the parser: each step is parsed against the schema the step before it was chosen to give, the native forms parse nested queries, and some choices are made again once types are known, so moving it to the planner needs an unresolved step node and a resolver that calls back into the parser, worth it when the planner has something to choose by (cost, row model) |

### Two-input nodes

| Node | Meaning |
|---|---|
| `Merge` | Interleave two ordered streams; rows level in position go left first, or by `-c` columns |
| `Join` | JOIN -snpsnp of a file: rows at the same position, inner |
| `LeftJoin` | LEFTJOIN -snpsnp, or JOIN -snpsnp -l: a left row without a match gets empty right columns, or `-e`'s value |
| `SegJoin` | JOIN of positions, segments and variants as old gorpipe's `SegOverlap` answers it: -snpsnp with the options `Join` does not take, -snpseg, -segseg, -segsnp and -varseg, with -r, -l, -e, -i, -n, -ic, -f, -maxseg, -xl/-xr, -xcis, -rprefix and -ref/-refl; any other option, -ir included, runs on old gorpipe |
| `VarJoin` | Old gorpipe's VARJOIN: the same variant joined — spans over the Ref, compared within `-span`, alleles making the same sequence — with -r, -l, -e, -i, -n, -ic, -rprefix, -norm/-nonorm, -span, -maxseg, -as and the Ref/Alt column options; any other option runs on old gorpipe |

### Expression tree (`LogicalExpr`)

`Column` · `Literal` · `BinaryExpr` (op: AND/OR/comparison/arithmetic) · `FunctionCall`

---

## Parser (`parser/`)

Hand-written recursive-descent parser; no grammar file.

```
QueryParser.parse(query)
  1. splitOnPipe()          — split on '|' respecting quoted strings
  2. parseSource()          — first stage: gor / pgor / partgor / nor + path
  3. parseStep() × N        — remaining stages:
                              top · where · select · calc · group · merge · sort
                              write · join · leftjoin · varjoin · atmax · atmin
                              <unknown>  ──►  OldCommand node
```

`Tokenizer` handles quoted strings, backtick identifiers, and numeric literals.

Unknown commands produce `OldCommand` rather than failing — resolved later by
`BridgedQueryPlanner`. This keeps the Java core ignorant of the old engine.

**CALC and WHERE.** gornew evaluates an expression natively only where it is known to answer as
old gorpipe does (`NativeExpressions`): columns and literals, AND/OR, comparisons of two numbers
or two strings, arithmetic on numbers, UPPER, LOWER and LEN, SUBSTR with start and stop (alike
wherever old gorpipe answers; where it fails on a start past the stop or the end, gornew cuts to
what there is), IF, NOT and IN. Old gorpipe types an expression by the first of int, long,
double and string its whole parses as, and has an IF of ints, doubles or strings only: so IF is
native with two ints (an int), two numbers (a double) or two texts to choose from, and not where
the expression has a long anywhere, which old gorpipe would work out as a double. NOT takes a
condition in brackets, and IN text and a list of quoted values only, as old gorpipe does. Old
gorpipe reads every number in an expression as the expression's type, and an empty cell as that
type reads it: 0 as a whole number, NaN as a double, the empty text as text. So in
`(Num + 1) / 2`, a double, an empty Num is NaN and the sum NaN, and in `Num * 1000000 + Big`, a
long, the product is a long. gornew compiles arithmetic at the widest of its own type and the
type of the expression around it, a comparison of numbers at the wider of its sides, and an
IF's branches at the IF's (`QueryPlanner.compileExpr`); a function's arguments and an IF's
condition are expressions of their own. A minus before a number negates it, -0.0 for 0.0 and an
int for an int, as old gorpipe's does. FLOAT and INT are native of a number or text, FLOAT of text
with a number for a default, ISINT and ISFLOAT of text: old gorpipe works FLOAT's argument out as
a double (an empty int is NaN) and INT's as a long or a double, and parses text with Java's
parser, failing on text that is not a number and INT out of an int's range. Of a column of
numbers, FLOAT with a default and ISINT/ISFLOAT read the text as written, which gornew does not
hold, so those are old gorpipe's. Old gorpipe works an IF's branches, and the right side of AND
and OR, out only for the rows that need them, so `if(isfloat(x), float(x), 0)` does not fail;
where a function can fail (`GorFunction.mayFail`) gornew does the same (`LazyIfExpr`,
`ShortCircuitExpr`, on a `SelectionVectorBatch` of the rows), and elsewhere works both sides out
for every row, which answers alike and is faster. Old gorpipe works a row out at a time, so it
passes on the rows before one it fails on, and a TOP after it may stop it first; a CALC or WHERE
whose batch fails finds the row (`RowsBeforeFailure`), passes on the rows before it, and fails
only if more is asked of it, releasing its input batch either way.
Text is checked for what can start a number before it is parsed, so a column of names costs no
exception a row (bench case `calc-float`: the same rows as old gorpipe, 30–46 MB allocated
against its 188–217). FORM, GFORM and EFORM are native of a number with a width and precision
written as whole numbers that make a format: `String.format` in the root locale, NaN written
bare. Text LIKE, RLIKE or `~` a quoted pattern is native: old gorpipe matches the whole text
against a Java regular expression, LIKE turning `*` into `.*` and `?` into `.` and leaving every
other character to the expression, `~` doing so upper-cased; a pattern that does not compile is
old gorpipe's (bench case `calc-form-like`: the same rows, 117–164 MB against 362–404).
REPLACE, CONTAINS, LISTADD and LISTHASANY of text are native: REPLACE as `String.replace`,
CONTAINS and LISTHASANY ignoring case by upper-casing both sides, an empty answer an empty cell.
LISTHASANY splits a list it is given in a column on commas but takes quoted items whole — a
quoted 'a,b' is one item, as old gorpipe's overload for quoted items has it — which the planner
decides from the call's text, since a CALC of a quoted value yields the same values as the quote.
LISTFILTER of text is native when its quoted filter sees only the item `x` and its place `i`
(from 1), is made of what is native, and cannot fail on an item; a filter naming another column,
or an input with a column named `x` or `i`, is old gorpipe's. The filter is parsed when the query
is planned — text in it in double quotes, as old gorpipe has it inside the single-quoted filter —
and compiled over a schema of its own; each batch's lists are split into one batch of items, split
as old gorpipe splits them (an empty list has no items, nor has the end after a last delimiter,
an empty delimiter makes each character an item), and the filter is worked out over that batch
at once, not an item at a time.
The REPLACE command is native with expressions that are: one for every column or one each, paired
in the order given, Chrom and Pos left out as old gorpipe leaves them out. `#rc`, the column being
replaced, is parsed as a placeholder and becomes that column in each column's own expression. Old
gorpipe reads `#rc` as text whatever the column holds, so an expression that reads it is gornew's
only for a column of text — checked, with the rest of the expression, once the types of the
sources are known, the step going to old gorpipe whole otherwise. A formula with double quotes
outside single ones, brackets or a backslash is old gorpipe's, as gornew does not split it into
expressions the way old gorpipe does.
Anything else — other functions, `~`, LIKE or RLIKE of a column of numbers, `+` joining text, text compared with
a number, a CALC whose result is a condition, a quoted value with a backslash (an escape to old
gorpipe) or in double quotes — becomes an `OldCommand` when old gorpipe is on the classpath;
without it, gornew's own evaluation answers or refuses. The decision is made in two steps: while
parsing, a source without a types line has only text columns, so only the expression's shape is
checked and the step is built natively provisionally; text then stands in for a number, in a
comparison and an IF as in arithmetic, so that a CALC can be typed before its input is. Once
`inferUndeclaredTypes` has worked out the source types, `oldWhereTypesDiffer` checks the types
and hands the step to old gorpipe if gornew would answer otherwise. Deciding on parse-time types
would send every `where Num > 3` on an untyped file to old gorpipe (bench case `calc-if`: the same
rows as old gorpipe, 12–18 MB allocated against its 78–86).

An old command that needs types (CALC, WHERE: `isTypeInformationNeeded`) is given, for each
column gornew only assumes to be text — one made by another old command, or read from an untyped
source and not inferred — the type old gorpipe would infer: `OldAnalysisAdapter.typedHeader`
runs old gorpipe's `InferColumnTypes` over the first rows (as many as old gorpipe buffers) and
puts them back in front of the input. So `calc x float(Num) | calc y x*2` sees `x` as a number,
as in old gorpipe, rather than failing with "Expression compiled as String".

---

## Optimizer (`optimizer/`)

Rule-based; rules applied in order to the full logical tree.

| Rule | Effect |
|---|---|
| `PredicatePushdownRule` | Moves `Selection` below `Projection` and into `Scan.pushedFilter` when source implements `SupportsFilterPushdown` |
| `ProjectionPushdownRule` | Prunes unused columns from `Scan.projection` when source implements `SupportsProjectionPushdown` |

`Optimizer.defaults()` returns both rules. Custom rule lists can be injected for tests or Track C
rules.

---

## Query Planner (`planner/`)

`QueryPlanner.plan(LogicalPlan)` is a tree-recursive visitor mapping each logical node to its
physical counterpart. Expressions are compiled by `compileExpr()`.

`OldCommand` nodes throw `IllegalStateException` from `QueryPlanner` — callers needing old-command
support must use `BridgedQueryPlanner` from `gornew-oldgor`.

---

## Physical Plan (`physical/`)

`PhysicalPlan` interface: `schema()` + `execute(ctx) → CloseableBatchIterator` + `children()` + `rowsOut()`.

Operators pull batches lazily from children. Data flows bottom-up through `CloseableBatchIterator`
calls.

### Operators

| Operator | Notes |
|---|---|
| `ScanExec` | Delegates to `DataSource.partitions()` + batch iteration |
| `SelectionExec` | Row-at-a-time predicate inside batch loop (vectorized eval: Track C Slice 19) |
| `ProjectionExec` | Column index reordering |
| `CalcExec` | Appends a computed column to each batch |
| `ThrowIfExec` | Passes batches on until a row meets the condition; the rows before it go on, and the failure is raised when more is asked |
| `MapExec` | Looks each row's key up in the file's `MapTable` and adds the values after its cells, a row for each of a MULTIMAP key's lines; where the input keeps its rows as lines, an output row is the row's line, a tab and the values, handed over whole |
| `InSetExec` | As a filter, the rows kept go on as a selection of their batch, or the batch itself when all are; with `-b`, each row is written with its 1 or 0 after its cells through `AppendedRows`. Bench case `inset` (two INSETs over the million uniform rows): 137 ms on heap and 115 on line against old gorpipe's 269; the traced old command it replaces took about twice gornew's time |
| `SplitExec` | A batch none of whose rows is split goes on as it is; otherwise each row is written to a new batch, whole or once per item. A split row is put together as one line and handed to the builder whole — of the batch's own line where it keeps lines, otherwise of the text its cells still hold — and the separator test of several columns is a scan of the line; a cell holding no text (an Arrow file's numbers) has the row written a cell at a time. Bench case `split` (two SPLITs over a million rows, four million out): uniform 1.3 s on heap, 1.4 on Arrow and on line against old gorpipe's 2.3; wide 4.3–4.8 s against 10.8. Against the bridge it replaces, run with `--as-old=split` over the million uniform rows: 2.0 s against 3.4 on heap, 1.9 against 3.5 on Arrow, 1.8 against 3.4 on line. Written a cell at a time, heap had taken longer than the bridge, which runs old gorpipe on a thread of its own |
| `RowNumberExec` | Adds each row's number after its cells through `AppendedRows` |
| `DistinctExec` | A filter: a row goes on, as a selection over its batch, unless its text — the line where the batch keeps lines, otherwise its cells rendered as the sink renders them — was already seen at its chromosome and position. Only the current position's texts are kept, end to end in one reused buffer, compared one by one up to 16 and through an open-addressing table past that. NOR input is one position throughout |
| `CsvSelExec` | Keeps the values cell of each group and bucket of the position being read (one `TreeMap` of groups, an array a group by bucket), and writes the groups out when the position is passed, each output row put together as one line and handed to the builder whole |
| `GrannoExec` | Holds a bin's rows until it closes, taking each group's aggregates as they pass, then hands the rows on in order, each with its group's aggregates — rendered once per group — after its cells through `AppendedRows` |
| `AppendedRows` | Writes an input row with cells added after it: where the input keeps its rows as lines, the line as read, a tab and the added cells, handed to the builder whole, so the row's cells are never parsed or rendered again; otherwise a cell at a time |
| `LimitExec` | Stops after N rows across batches |
| `GroupWindowExec` | Accumulates rows in a genomic bin; emits aggregate on bin change, the bin's groups sorted by their `-gc` values tab-joined as text, as old gorpipe orders them |
| `AtExtremaExec` | Tracks max/min within a window; emits on window change |
| `MergeExec` | Two-pointer merge of ordered streams; compares `-c` columns only for rows level in position |
| `JoinExec` | Sliding-window merge-join; `leftOuter` flag for JOIN vs LEFTJOIN |
| `VarJoinExec` | Port of old gorpipe's VARJOIN: right rows kept by allele-count key until no later left variant reaches them, the right side read forward by a cursor that answers as old gorpipe's seeking source does (`VariantAlleles` compares the alleles) |
| `SegJoinExec` | Port of old gorpipe's `SegOverlap`: right spans kept, by `-xl`/`-xr` text, until no later left row reaches them, read forward by the same cursor as VARJOIN's (`OldRightCursor`) |
| `SortExec` | Materialises all batches, sorts, re-emits; input already in order is passed on as it came. Past its memory budget it sorts runs and spills each as text lines, each cell as the query would write it (an empty cell null; a tab, newline, carriage return or backslash in a value, and empty text that is not null, escaped, the run marked as having escapes). A run is written a chunk of rows at a time, column by column, as rows in sorted order lie all over the column buffers; the merge reads the runs as bytes, compares cells where they lie and hands each row on as its line |
| `WriteExec` | Materialises to `.gor` file; emits `##types` header line; writes a hidden `.partial` file beside the target and moves it into place once every row is written, deleting it when the query fails |
| `PartitionedPlanExec` | Runs N sub-plans in parallel via `ExecutorService`; merges ordered output |

### Expression layer (`physical/expr/`)

All implement `PhysicalExpr.eval(RecordBatch) → ColumnVector`.

| Expr | Notes |
|---|---|
| `ColumnExpr` | Extracts column from batch by index |
| `LiteralExpr` | Returns constant scalar wrapped as ColumnVector |
| `CompareExpr` | `<`, `>`, `=`, `!=`, `<=`, `>=` |
| `ArithExpr` | `+`, `-`, `*`, `/`, `%` |
| `AndExpr` / `OrExpr` | Short-circuit boolean |
| `FunctionCallExpr` | Dispatches to `GorFunction` |

Current implementation: row-at-a-time evaluation inside the batch loop.
Vectorized batch eval is planned for Track C Slice 19.

---

## Script Layer (`script/`)

Handles multi-statement GOR scripts with CREATE blocks, variable substitution, and subquery
rewriting.

```
ScriptParser.parse(source)
  1. expandDefs()              — substitute DEF name = value aliases (up to 10 passes)
  2. extractInlineSubqueries() — rewrite <(...) → anonymous CREATE blocks
  3. splitStatements()         — split on ';'
  4. classify each statement   — CREATE name = ...  |  main query
  → Script(creates: List<Statement>, main: Statement)

ScriptExecutor.run(source, sink)
  1. applyVariables()          — substitute #name# from ExecutionContext variable map
  2. ScriptParser.parse()
  3. for each CREATE:
       compute SHA-256 of effective query text
       on cache hit:  open cacheDir/<hash>.gor as TsvFileDataSource
       on cache miss: execute → write to cacheDir/<hash>.gor
  4. parse main → LogicalPlan
  5. Optimizer.optimize()
  6. PgorExpansion.plan()      — expand PGOR Scan into per-chromosome sub-plans
  7. PhysicalPlan.execute()
  8. StdoutSink.drain()

ScriptContext
  — wraps ExecutionContext; overrides open() to resolve CREATE name aliases
  — exposes cacheDir path
```

### PgorExpansion

`PgorExpansion.plan(logical, planner)` detects a `Scan` backed by `PartitionedGenomicDataSource`.
For each chromosome partition it rewrites that `Scan` node to a `SinglePartitionDataSource`, plans
it independently, and wraps all sub-plans in `PartitionedPlanExec`. Non-PGOR queries pass
through unchanged. The partitions are the build's chromosomes in the text order of their names
(`StandardChromosomes.HUMAN`: chr1, chr10, ..., chr19, chr2, ...), the order a GOR file holds
them and old gorpipe's PGOR writes them, so the joined output is in order. A sub-plan reads the
genomic sources a MERGE brings in for its partition's chromosome only (`Partition.chromosome()`,
`RangeBoundedDataSource`), as old gorpipe reads every source of a PGOR query for its range; read
whole, each partition merged in all of the other file. A JOIN seeks its other source by the rows
it matches, so it needs no bound.

A WRITE that ends the query is planned once, over what the partitions gave
(`QueryPlanner.planOver`), as old gorpipe takes a final WRITE off the query it runs per
partition. Copied into every partition, each wrote the file anew and the last to finish was left
— an empty one for a chromosome with no rows. Old gorpipe's own CLI gets the same wrong file for
`pgor ... | write <file>` (each partition's query keeps the WRITE, and its result cache can skip
the write altogether), so gornew differs from it there, writing every row. A WRITE to a
dictionary folder (`-d`, a `.gord`) or of a file per value (`-f`) is written per partition, as
old gorpipe writes it.

---

## Execution Support (`execution/`)

| Class | Role |
|---|---|
| `SimpleContext` | Concrete `ExecutionContext`; owns `OldSessionBridge` and `ExecutorService`; holds variable map, cache dir, optional `GorAuth` |
| `StdoutSink` | Drains a `CloseableBatchIterator` to stdout as tab-delimited text |
| `QueryIdMdc` | Generates/sets/clears a UUID in SLF4J MDC for log correlation |

`SimpleContext` wires up auth: `open(path)` routes to `bridge.openDataSourceWithAuth()` when
`auth != null`, otherwise to `bridge.openDataSource()`.

---

## Functions (`functions/`)

`GorFunction` — functional interface: `eval(ColumnVector... args) → ColumnVector`.  
`FunctionRegistry` — static map; `get(name)` returns function or null.

Native: `upper`, `lower`, `len`, `substr`, `if`, `not`, `in`, `float`, `int`, `isint`,
`isfloat`, `form`, `gform`, `eform`, `like`, `rlike`, `~`, `replace`, `contains`, `listadd`,
`listhasany`, `listfilter`, `trim`, `left`, `right`, `posof`, `md5`, `decode`, `min`, `max`,
`round` — each only where `NativeExpressions` finds it answers as old gorpipe
does (see **CALC and WHERE** above). Any other old gorpipe `CalcLib` function, or a native one
outside those bounds, runs on old gorpipe through an `OldCommand` step.

---

## Macros (`macros/`)

`Macro` / `MacroRegistry` — macro expansion of named script patterns. Holds identity macros for
`pgor` and `partgor` only; PGOR's per-chromosome split is done by `PgorExpansion`, not here.

---

## DataFrame Builder (`dataframe/`)

`DataFrame` — fluent Java API for building and executing logical plans programmatically without
writing GOR script text. Used in unit tests and service embeddings.

---

## CLI (`cli/`)

`GornewCli` (picocli `@Command`):

| Flag | Default | Purpose |
|---|---|---|
| `<query>` | (required) | Query string to execute |
| `--project` / `-p` | CWD | Project root directory |
| `--parallelism` | CPU count | `ExecutorService` thread pool size |
| `--var name=value` | — | Populate `#name#` variable map (repeatable) |
| `--cache <dir>` | `$TMPDIR/gornew-cache` | CREATE result cache directory |
| `--explain` | false | Print plan trees without executing. Each CREATE is planned and registered as a file of its header only, so a later statement is planned as in a run; a statement whose planning fails while it names a CREATE is reported as not planned, the message saying this may be because planning reads the CREATE's rows (old CSVSEL its tag table), and so is any statement reading it, and explain still succeeds. A native CSVSEL whose selection is a CREATE shows no tags (`tags=0`) |

**Start-up.** A query run from the command line spends most of its first half second loading
classes: logging set up from `logback.xml`, and, for a query with a step on old gorpipe, old
gorpipe's command registry and session, and its calc functions, which make several hundred
classes the first time an expression is parsed. The `gornew` launcher therefore loads these
classes from a class data sharing archive (`src/launcher/cds.sh`, spliced into the start script
by the build). The archive is made once for each install and Java, in the background on the
first run, by `StartupTraining`, which runs a few small queries natively and on old gorpipe
under each row model with `-XX:ArchiveClassesAtExit`. Its name is taken from the install's jars
and the Java binary, so a changed jar or Java gets a new archive and a stale one is never used.
Archives are kept in `~/.cache/gornew` (`GORNEW_CDS_DIR` to place them elsewhere, such as one
trained when an image is built); `GORNEW_CDS=off` turns this off. With the archive, a bridged
`calc | top 1` starts in 0.56 s instead of 0.80, `top 1` on old gorpipe in 0.42 instead of 0.62,
and a native `top 1` in 0.38 instead of 0.43. Only the command line gains: a server's JVM starts
once.

---

## Old gorpipe Bridge Module (`gornew-oldgor/`)

No subpackages.

| Class | Role |
|---|---|
| `CommandRegistryAdapter` | Looks up commands by name from old gorpipe `GorPipeCommands` registry; returns `CommandInfo` |
| `OldAnalysisAdapter` | `PhysicalPlan` implementation; holds a child plan and an `Analysis` factory; bridges `RecordBatch` iteration into `Analysis.process(Row)` calls; re-invokes factory per execution so state is fresh. A row of a batch that keeps its lines (line, heap and Arrow batches read from text, `LinesBatch`) goes to the command as old gorpipe's row of that line, given the cell ends the batch already holds rather than finding its tabs again, and rows of one chromosome share its name; finding the tabs again was a quarter of what feeding a command cost. The rows the command emits go back into a batch sized for them at once (`BatchBuilder.expectLineBytes`). VERIFYORDER over the million-row wide file: 1447 ms CPU to 769 on heap (old gorpipe 702); Arrow had taken no line path, 1624 to 766. A row the command hands on untouched — the very row object it was given, its text, cell ends, chromosome and position as they were — goes on as the input batch's own row, the batch itself or a selection of it (`SelectionVectorBatch`), under the command's column names when it only renamed them (RENAME); rows it made or changed are written into a new batch as before, in the order they came. Reading stops once such a batch is waiting, so a selective command holds one input batch at a time. VERIFYORDER over the million wide rows: 1405 MB allocated to 994 on heap, 741 ms CPU to 665 (old gorpipe 539 MB, 711 ms); what is left is the scan's own batch and a String and cell-end array per row going in. A command making every row it emits (VARNORM, bench case `old-rebuilt`) still has each written back: 2.86 GB against old gorpipe's 2.0 on the same file. The rows it emits are cut into output batches on the caller's thread, in order, and each batch is built on a shared pool (`gornew.oldgor.buildThreads`, half the processors, 2..8), two ahead of the consumer (`gornew.oldgor.buildAhead`), while the command goes on with the input — only while a batch is being built, so a batch of input rows handed on untouched still stops the reading; the command itself stays on the caller's thread, since old gorpipe's analyses are not made to be called from several. The pool's tasks never wait, so bridged commands sharing it, nested or not, cannot deadlock. A batch is built on the caller's thread when nothing would overlap the building: the first one, so a query that takes one batch and stops reads no further and starts no thread, as with the scan's prefetching; the last, cut once the input is done with none ahead of it; and rows up to a batch handed on untouched, past which nothing is read. Closing waits for batches being built and closes them rather than interrupting, as Arrow's buffers need. Building later and elsewhere assumes, as cutting batches at all already did, that a command does not change a row after emitting it. Measured before building, in the bench's shared JVM: over a million rows (CSVSEL 400,000), PIVOT, PEDPIVOT, GTGEN and CSVSEL cost 11–30% more on the bridge than on old gorpipe, the commands' own cost with the input's scan taken off; in fresh processes PIVOT over the million wide rows cost 0.7 s more, and the query as a whole was faster on gornew, whose scan is. In the bridged profile building output batches was 7–11%, feeding rows in 2%, so only output was moved. PIVOT over the million wide rows, written out, in fresh processes: about 5.0 s to 4.55 on heap and 4.9 to 4.5 on line (old gorpipe 5.1–5.3); uniform 5–9% less. More than two ahead measured no better. PIVOT making its output rows (`RowBase.<init>`) looked like the rest of the gap — up to a third of the bridged profile, a few samples of old gorpipe's — but the whole step that emits them (`sendToNextProcessor`) took about the same share of the main thread in both, 59–69% against 72%, so the samples look moved between frames rather than added; which frames the profiler charges is not established. These were single runs on a loaded machine, and the row-building share varied from 16% to 31% between two identical gornew runs. Finding the tabs with `String.indexOf` made old gorpipe slower on wide rows (cells of a few characters), and was dropped |
| `BridgedQueryPlanner` | Extends `QueryPlanner`; overrides `plan()` to intercept `OldCommand` nodes; maps them via `CommandRegistryAdapter` → `OldAnalysisAdapter`; delegates all other nodes to `super.plan()` |
| `OldCommandHeaderResolver` | `OldCommandResolver` for the parser: initialises an old command for the input header to learn its output header, and whether it only renames columns |
| `AdapterPlanner` | Extends `BridgedQueryPlanner`; runs WHERE, TOP and SORT -c as old commands over row views holding only the columns they read |

`BridgedQueryPlanner` also handles header-only transforms (e.g. RENAME): if `CommandInfo.init()`
returns a null `Analysis` step, the command is planned as a renaming `ProjectionExec` — the
input's batches go on unchanged, under the new names, and old gorpipe never sees the rows.
`OldCommandHeaderResolver` asks old gorpipe for a command's output header when the query is
parsed (see Column Flow and Command Implementations).

The bridge is the only code that knows about old `Analysis` / `GorContext` types. It is written
in Java, like the rest of gornew, and calls old gorpipe's Scala classes from Java: `|` as
`$bar`, a `var` through its `name_$eq` setter, Scala lists through `scala.jdk.javaapi`. It has
no Scala sources and is not compiled with the Scala plugin. Its classes are in
`org.gorpipe.gornew.oldgor`.

---

## Auth Passthrough

```
ExecutionContext.auth()        Optional<GorAuth>
SimpleContext.setAuth(auth)    populates the field
SimpleContext.open(path)       routes to openDataSourceWithAuth when auth != null
OldSessionBridge
  .openDataSourceWithAuth()    sets GorSession.currentSession thread-local
                               tries native sources first (no auth needed)
                               sets session → opens adapter source → restores session in finally
```

Native sources (`.gor`, `.gorz`) bypass auth — they read local files directly.

---

## Column Flow and Command Implementations

These are the design principles gornew is built to. Each is stated once; when a decision is
refined, its entry here is updated rather than a new one added.

### Principles

1. **Columnar for as long as possible.** Data stays in columns from the source through every step
   that can work on columns; rows are formed only where a step needs them (an old gorpipe command,
   the final output), and then a batch at a time: `execution/BatchLines` lays a batch out as
   lines a column at a time, for the output and for the rows an old command is fed. A step that
   keeps rows for later — JOIN's right rows, the left row VARJOIN is matching, the extreme row of
   an ATMAX/ATMIN bin — holds each where it lies, its batch kept open until the row is written,
   and writes the rows it has noted a column at a time; it does not copy each into a buffer of
   its own first. A batch is held only while a row of it is still to be written (for ATMAX without
   -gc at most three: the cursor's, the bin's extreme row's, the output's; with -gc one more for
   each group's extreme row in a different batch), and closed by the last holder to let it go. VARJOIN's kept right rows are the exception still copied, and only those
   a later left variant can still be compared with.
2. **Real types.** The row models (heap, arrow, line) hold typed columns. A source that declares
   its types — Arrow, Parquet — is taken at its word and never re-inferred. Any other column is
   inferred, the way old gorpipe infers it (first 10,000 rows), only when some step reads it as a
   number; a column only routed, or read as text, stays text. A text file's `##types` line only
   hints, as it does to old gorpipe, which works the types of the columns it reads out from the
   rows whatever the line says: a column the line calls I but which holds 1.5 is a double, one it
   calls S but which holds numbers is a number, one it calls L whose first rows fit an int is an
   int, whose arithmetic wraps as old gorpipe's does. The line still gives the types of the
   columns no step reads as numbers, which are passed on and written as it said. A later value
   past the type the first rows gave fails, as old gorpipe's "Number is too large for Int" does. Under the
   heap and Arrow models a batch read from text keeps the lines it was read as (`LinesBatch`):
   a cell is read where it lies, a row is copied or written as the line it is, and under Arrow a
   column is laid into an Arrow text vector only when something reads it as a vector — a kernel
   comparing or hashing it as text, or an Arrow file being written. Laying out every column of
   every batch was most of what a text read cost under Arrow, for columns a query never reads
   and rows a filter drops; a kernel that only has a loop for typed vectors takes such a column
   through the generic path rather than laying it out to decline it. A numeric column stays
   text, keeping the file's spelling, until a step reads it as a number, which parses that
   batch's column once and keeps the values (`-Dgornew.arrow.parse=text` parses on every read
   instead, for a column laid out). A cell that spells no number is an error only when it is
   read.
3. **Answers match old gorpipe.** Empty cells, number spelling, comparisons and sort order follow
   old gorpipe. Every change is checked by queries run through both engines. A departure is made
   only on purpose, where matching would cost much and the old answer is no more right than the
   new, and each is listed here:
   - **MERGE rows level in position go left first.** Old gorpipe orders rows at the same position
     by the rest of their text, so it reads every column of both inputs and pruning stops at it;
     gornew puts the left input's rows first, in their own order, then the right's, and reads
     only Chrom and Pos. A self merge of a wide file kept to three columns
     (bench case `merge-select`) holds 15 MB against old gorpipe's 190. `merge -c cols` orders
     such rows by the columns named, as old gorpipe does: as text, `:n` as numbers (an empty cell
     is NaN, other text not a number is an error), `:r` reversed; rows still level go left
     first. When both inputs have the same columns, `-c` naming every column after Pos gives old
     gorpipe's order. A `-c` column the right input holds at another place runs on old gorpipe
     and so keeps its order. MERGE's other options, -s, -i, -u and -e, are native and pick
     columns as old gorpipe does: each from the first of its name on a side, regardless of case. `NativeVsOldCommandTest`
     compares `-c` with old gorpipe, at several batch sizes, and lists the queries that differ
     without it.
   - **CSVSEL reads a value from the `values` cell alone.** Old gorpipe reads a row's values
     from where the cell starts on into the cells after it, so a cell too short for a tag's value
     gives the next cells' text, tab included, as a broken row; gornew fails, saying which tag's
     value is missing. The two differ only where `values` is not the last column.
4. **Batches always.** Every operator — adapter or native — consumes and produces batches of rows,
   never single rows, so that columnar work can be added to any step later without changing its
   neighbours, at no cost to the line model. The batch size is one setting per query,
   `ExecutionContext.defaultBatchSize()` (the CLI's `--batch-size`), which every reader and
   operator asks for when the query runs; its default is the process's, `api/Batches` (the system
   property `gornew.batch.size`, 1024 rows; 100–1000 is the intended range). An Arrow file keeps
   the batches it was written with.
5. **Two implementations of a command, in order.**
   - *Adapter*: the old gorpipe command runs unchanged, with gornew's new functionality (column
     flow, pruning, typing, batching) added around it. This is the low-risk path and covers every
     command. Adapters are layered, most general first:
     - a **generic** adapter that fits any command: it reads every column, and nothing is known
       of where its output columns come from (`OpaqueAdapter` + `OldAnalysisAdapter`);
     - **group** adapters for a family of commands that behave alike: header-only commands
       (RENAME, PREFIX) that only rename columns (`HeaderOnlyAdapter`, run as a renaming
       `ProjectionExec`); column subsets and reorderings (HIDE, TRYHIDE, TRYSELECT,
       COLUMNREORDER, COLUMNSORT: read nothing, copy the kept columns — only while every output
       column is an input column by name and the position stays first; run as a
       `ProjectionExec`, NOR input included, old gorpipe never seeing a row);
       row filters on one expression (TRYWHERE, UNTIL, and THROWIF where gornew does not evaluate
       its condition: read what the expression names);
       rows skipped or counted (SKIP, ROWNUM: read nothing but ROWNUM's `-gc` columns); commands
       appending computed columns (CALCIFMISSING and CALC of several columns where gornew does
       not evaluate an expression: read what the expressions name); commands
       appending columns from the columns their options name (RANK, GRANNO: read the column
       ranked and those grouped by or aggregated; rows PRESERVED but for RANK -rmax and GRANNO
       -range; COLSPLIT: reads the column split, rows PRESERVED; MAP where gornew does not answer
       it (`MapLookup`), MULTIMAP likewise, INSET where gornew does not answer it (`InSet`): read the
       `-c` columns — INSET FILTERED, or PRESERVED with -b; MAP PRESERVED with -m and without
       -not or -l; neither -ordered nor -cartesian is claimed); SPLIT where gornew does not answer it (`Split`)
       (reads the columns it splits, makes them anew, copies the rest); FIRST where gornew does not answer it (`Limit`), as TOP;
     - **per-command** adapters that describe one command exactly (REPLACE: reads the columns it
       replaces and what the expression names; WHERE, TOP, SORT -c run as old commands over row
       views in `AdapterPlanner`).

     How an old command runs follows from how much is known of it:
     - columns picked and ordered, each row passed on (HIDE, TRYSELECT, ...): a `ProjectionExec`
       over the input; old gorpipe is not run at all;
     - a claim about rows (`OldHeader.Rows`: PRESERVED — one row out per row in, in order,
       whenever the command hands it out — or FILTERED — one or none, as each row comes):
       `TracedOldCommandExec`. The command is set up against the full
       header it was described with, so columns named by number or range mean what they meant,
       but is shown only the cells it reads, the rest empty. Its output takes every carried
       column from the input's own vectors (a selection over them when rows were dropped) and
       only the columns it makes from the text it wrote, each cell read where it lies in that
       text. A command that makes no column and carries every input column in place hands on
       the input batch itself, or a selection over it, so a batch read from text keeps its lines
       and is written out as them: bridged WHERE on a wide file 11% faster. A PRESERVED command's rows are paired with
       the input rows in order, so one that hands a bin's rows on when the bin closes (RANK
       without -rmax, GRANNO without -range) is traced too, its input batches held until every
       row of them is answered. The claim is checked as rows come — more out than in, fewer by
       the end, a row paired with one at another position, or a FILTERED command answering a
       row late — and a breach fails the query;
     - anything else: `OldAnalysisAdapter`, whole rows as text both ways.

     Adjacent steps on old gorpipe run as one old pipeline (`BridgedQueryPlanner.planRun`):
     rows pass from step to step as old gorpipe's own, and only the first step's input and the
     last step's output are batches, where each step on its own takes a batch and gives one
     back. A step joins the run below it when it was described for exactly what that step gives,
     every column in place; a step that only renames columns, a WRITE, or any native step ends a
     run. Between steps the types a step needs are inferred as old gorpipe infers them in its own
     pipelines (`PipeInstance.injectTypeInferral`), so the run answers as old gorpipe does. A run
     whose steps are all traceable and make the same claim — all PRESERVED, or all FILTERED — is
     traced as one command, its header composed from the steps' (`compose`): shown the input
     cells any step reads, its carried columns taken from the input, its claim checked at its
     ends. Any other run goes through `OldAnalysisAdapter` whole. What is given up inside a run is
     what tracing gives each step alone — the cells it does not read left out, the claim checked
     between steps — and the per-step row counts in a plan. On 1M rows with every command on old
     gorpipe: `where | calc | select` 45% faster, `calc | where | sort | top` 33%, `merge |
     distinct` 26%, two to five REPLACEs 10–14%; a run whose time is the commands' own (SPLIT,
     MAP) gains little. `--fuse-old false` on the CLI, `ExecutionContext.fuseOld()`, or the
     property `gornew.fuseOld=false` runs each step on its own.

     The line model holds each batch's rows as one byte block, a row's cells side by side, as
     heap and Arrow do for a batch read from text (`LinesBatch`), so where the command sees every
     input column in place a row's text is that span decoded once, not built cell by cell.
     Otherwise the row is written as bytes — the cells it reads, tabs for the rest — and its
     tabs found in one pass over them. Rows going back the other way are taken as lines: a
     String row's text is encoded in one pass, its bytes as many as its characters exactly when
     it is ASCII (bridged MERGE on a wide file 7% faster than a character at a time).

     What is known about an old command is worked out once, when the query is parsed, and kept
     on the plan in `OldHeader`: the header old gorpipe gave, and — for a described command —
     which input column each output column copies unchanged and which input columns it reads
     (the bridge's `OldCommandAdapters` describes them). The schema's types and the column flow
     (`DescribedOldCommandAdapter`) both come from that one record. A copied column keeps its
     type and identity; a column the command makes — computed or replaced — is text of unknown
     type, since old gorpipe works its type out from the expression. Knowing what an old command
     reads lets the optimizer drop columns before it; the command is still set up for the header
     it was described with, and fed an empty cell for each column dropped. An expression is taken
     to read every column whose name occurs in its text, and every column if it reaches columns
     without naming them (`#3`, `$3`, `#rc`, COLS2LIST). NOR rows reach old gorpipe behind the
     two placeholder columns old gorpipe itself puts in front of them.
   - *Native*: a full re-implementation that makes full use of the columnar model (vectorized
     WHERE, CALC over arrays, MERGE, JOIN, GROUP, SORT).

   Every native command keeps its adapter: a query can run any native command as its old
   gorpipe original instead (`--as-old where,group` or `all` on the CLI, `gornew.asOld` for the
   process, `ExecutionContext.asOld()`), on the same data and row model, to compare the two —
   answers in `NativeVsOldCommandTest`, which holds the old route to old gorpipe's answers and
   lists every native command known to answer differently; cost with the benchmark run under
   `-Dgornew.asOld`. A native step describes itself and an old command is described by what old
   gorpipe said of it; the two are never mixed, so MERGE run on old gorpipe is never read as
   native MERGE.
6. **Every step describes its columns.** For each input: the columns in (ordered header), the
   columns it uses (reads values of), and which of those it reads as numbers; for its output: the
   ordered header, each column's origin (carried from which input column, produced, or unknown).
   Each column has an **internal id**, a **name** and a **type**:
   - a column carried unchanged keeps its id — through WHERE, SELECT, a RENAME — so it is traced
     by identity, not by a name that may change or that two columns (both sides of a JOIN) share;
   - a column a step makes, or one carried from several inputs (MERGE), gets a new id;
   - ids are assigned by the analysis, not stored on the plan, since rules and macros keep
     reshaping the plan.
   - a carried column whose name depends on other input columns being there names them
     (`OutColumn.namedBy`): a JOIN adds `x` to a right column whose name the left already has, as
     old gorpipe does, so a needed `Countx` keeps the left `Count` from being pruned.
   Every native step describes itself (`LogicalPlan.flow`, which the sealed plan interface makes
   every node implement, so a new step cannot be added without saying what it reads); adapters
   are for old gorpipe commands only. The less an adapter knows, the more it must claim:
   reporting a column as used when it is not only costs an optimization, the reverse gives wrong
   answers.
7. **Two passes over the pipe.** Forward, from the sources, each step gets its input headers with
   types. Backward, from the result, each step learns which of its output columns something
   downstream needs (`PlanFlow.typedNeeded`), and so what it needs from its inputs: what it uses,
   plus whatever it carries that is needed. What a source must deliver is passed to the driver
   reading the data (file, database, object store), which then reads only those columns.
8. **Old commands describe their headers at parse time.** The parser asks old gorpipe (through an
   `OldCommandResolver` supplied by the bridge) what header an old command gives, so later
   steps can name columns it renamed or added. Types are not stored with that header; they are
   taken from the input each time, since source types can still be inferred after parsing.
9. **The core does not depend on old gorpipe.** gornew compiles and publishes without it, and
   finds it at run time through `ServiceLoader` (`planner/OldEngine`). The command line's
   distribution, the benchmark and the tests carry the bridge; without it a query with an old
   command fails to plan. Each run of a query has its own old session, set up only if the query
   uses an old command, carrying the query's project root and security context
   (`ExecutionContext.securityContext()`), and closed once the results have been read.

### Where it lives

| Piece | Class |
|---|---|
| Per-step description | `flow/StepFlow`, `InputFlow`, `OutColumn`, `ColumnRef` (input + position) |
| Typed header with ids | `flow/FlowColumn` (id, name, type, declared) |
| Both passes | `flow/ColumnFlowAnalyzer` (forward, assigns ids), `flow/PlanFlow` (backward: `liveColumns`, `typedNeeded`, `assumedFromSources`) |
| Native steps' columns | `LogicalPlan.flow` on each node (`Scan`, `Selection`, `Calc`, `Merge`, ...; the joins share `logical/Joins`) |
| Old commands' columns | `flow/CommandAdapters.forOldCommand` → `HeaderOnlyAdapter` / `DescribedOldCommandAdapter` for an old command old gorpipe described, else an adapter registered for it, else `OpaqueAdapter` |
| Old-command header and description | `parser/OldCommandResolver`, `logical/OldHeader`; the bridge's `OldCommandHeaderResolver`, `OldCommandAdapters` |
| Finding old gorpipe | `planner/OldEngine` (ServiceLoader); the bridge's `BridgedOldEngine`, in the CLI distribution's `lib`, the benchmark's and the tests' runtime classpath — not in gornew's POM |
| Pruning to the driver | `optimizer/ColumnPruningRule` → `Scan.withProjection` → `ScanExec` → `DataSource.scan(columns)` |
| Typing undeclared sources | `QueryParser.inferUndeclaredTypes` → `InferredTypesDataSource` / `DataSource.withTypes` |

### Open items

- A PGOR query that fails has printed the rows of the partitions before the failing one, where
  old gorpipe, which writes each partition to a cache file before joining them, prints none.
  A plain GOR query prints what it has in both, and the exit status says the query failed.
  Holding PGOR's output back would take spilling every partition to disk; a file WRITE is
  where a partial result could pass for a whole one, and it is taken care of (see `Write`).

- ATMAX/ATMIN with -ordered runs on old gorpipe. With -gc they read every column: a bin's rows
  at the same position go out in the order of the rest of their text, as old gorpipe has them.
  A row's group is looked up where its values lie, as GROUP does, and that text is made once a
  row, when its bin is sorted; the chromosome is compared only for a whole-genome bin (bench
  case `atmax-gc`, wide: the Arrow model 65→33 MB allocated, and faster than old gorpipe).
- VARJOIN with -stdin, -p (which only bounds -stdin) or -s (a right file's source column) runs on
  old gorpipe; -ir, -xl/-xr and -xcis are native, -ir sorted over a thousand positions after, as
  old gorpipe does. The native form keeps old gorpipe's reading rules, quirks included, so it answers the same: a right variant whose Ref
  reaches back further than `-maxseg` can be passed over as the left side moves on, and
  chromosomes whose names sort before `chr` never join. Bases neither variant's Ref covers
  compare as N, as old gorpipe has no reference sequence in the sessions gornew opens for it; one
  configured with a reference would read them from it. `VarJoinOnOldGorpipeTest` compares the
  two on random variants under every native option.
- Native VARJOIN and JOIN open a right file again at each chromosome the left side reaches, as
  old gorpipe seeks it (`PhysicalPlan.executeFrom`, bench case `varjoin-chrom`); a right side
  that is a query rather than a file is read forward from its start. The cursor ends what it
  reopened at that chromosome itself: a source need not stop exactly at a range's end — an
  Arrow file under the Arrow model hands out a batch whole, the next chromosome's first rows with
  it — and such a row would otherwise stand in for the next chromosome's seek. A range on an
  Arrow file stops at the first batch past it under every model; the batches recorded as
  crossing chromosomes are all candidates, and it used to read on through every one of them.
- Native JOIN of segments keeps old gorpipe's reading rules, as VARJOIN does: the right side is
  read from `-maxseg` before a left row, so a longer right segment that starts before that is
  not joined. Without `-maxseg` old gorpipe reads a right file's longest segment from its first
  10 million rows; gornew reads a file as if no segment were too long, which answers the same
  unless a longer one comes after those rows, where gornew joins it and old gorpipe can miss it.
  A right side that is a nested query is read 3,000,000 bases back, as old gorpipe does. JOIN
  -ir, and options gornew does not know (-t, -p, -lstop, -segvar, ...), run on old gorpipe
  (bench cases `join-snpseg`, `join-snpseg-incl`, `join-segseg-count`: the same rows as old
  gorpipe; heap allocation for `join-snpseg` 298→93 MB, time level with old gorpipe within
  the bench's spread).
- Old commands other than those above have only the generic adapter: they read every column,
  which stops pruning and inference at them. More group and per-command adapters are added by
  use, each with a pruned parity case against old gorpipe; a wrong description gives wrong
  answers silently, since a column it says is not read arrives as an empty cell.
- `OldAnalysisAdapter` hands old gorpipe one row at a time from each batch, as text, since old
  commands run unchanged and take rows one by one; that stays until a command is re-implemented.
  For a command with a row claim only the cells it reads are made into text and only the
  columns it makes are read back (measured when the bench case `old-command` ran REPLACE: 74–97 MB against old
  gorpipe's 107 on the uniform data, 114–214 against 351 on the wide; and GRANNO, before it
  was native, wide:
  heap 206→166 MB and Arrow's off-heap 119→60 against the generic path, Arrow 144→83 ms; heap
  and line look slower at that size, 90→125 and 86→111 ms, but on a million wide rows the line
  model is faster traced, 3.75→3.3 s of CPU, and heap within 7%, 3.85→4.1 s, as what goes on is
  columns to write rather than the line old gorpipe made). The generic path, for commands without a claim, still turns every
  cell into text going in: a row cannot be traced to the input there, so every cell has to go
  through the command. Coming out, a row it hands on untouched goes on as the input's own row;
  a run of such rows shorter than 64 between rows the command made is written out with them
  instead, as a selection a row or two long would cost what a whole batch does (MERGE run on old
  gorpipe made a batch of every row: 9.8 GB allocated for a million rows merged with themselves,
  0.74 GB after); only rows it made or changed are turned back from text (`old-rebuilt`: VARNORM over the
  million wide rows allocates 2.86 GB against old gorpipe's 2.0). Either path stops reading its input once the command wants no more
  rows, as FIRST and UNTIL do.
- MERGE copies each output row once its order is known, where old gorpipe passes the row
  object on. On wide data interleaved row by row (bench case `merge-c`, heap) that is about
  95 MB allocated for the output on top of 87 MB for reading both inputs, against old
  gorpipe's 117 — short-lived allocation, not memory held. Batches one side passes whole are
  handed over uncopied (`merge-tail`), and a merge followed by SELECT copies only what is kept
  (`merge-select`). Output batches viewing the two inputs' batches through the order would
  avoid the copy, but every step after would read through that view a cell at a time, and one
  holding batches would hold both inputs' with them.

---

## Key Design Decisions

**Sealed `LogicalPlan`**  
All permitted nodes are listed at the interface. Adding a node requires editing the interface
declaration — the plan taxonomy is explicit and exhaustive.

**`OldCommand` as a first-class logical node**  
Unknown parser tokens become `OldCommand` nodes rather than failing. `QueryPlanner` (no old
engine dependency) throws when it sees one; `BridgedQueryPlanner`, in the bridge module, handles
them. The core stays independent of the old engine.

**gornew is Java only**  
Every gornew module, the bridge to old gorpipe included, is written in Java. Old gorpipe's
commands stay in Scala and are called from Java; no gornew code is Scala.

**Capability markers as interfaces**  
`SupportsFilterPushdown` etc. are plain interfaces. Optimizer rules use `instanceof` checks — no
registration or annotation processing required.

**Native-first, adapter fallback**  
`OldSessionBridge` always tries native readers first, covering the fast path for common local
formats. The adapter path covers the long tail of 40+ formats and URL schemes.

**`##types` round-trip**  
`WriteExec` emits `##types:S,I,...` after the column-name header. `NativeSchemaInference` reads
and applies it on the next open, as a hint: a column a step reads as a number has its type worked
out from the rows, as old gorpipe works it out (see Real types).

---

## Query Execution: End-to-End Trace

For `gor file.gorz | where Pos > 1000000 | top 10`:

```
GornewCli.call()
  └─ SimpleContext (projectRoot, parallelism, queryId)
  └─ ScriptExecutor.run()
       └─ applyVariables()           (no-op — no #vars#)
       └─ ScriptParser.parse()       Script(creates=[], main="gor file.gorz | ...")
       └─ QueryParser.parse()
            ├─ parseSource()         → Scan(GorzFileDataSource)
            ├─ parseStep("where …")  → Selection(Scan, BinaryExpr(ColumnExpr, LiteralExpr))
            └─ parseStep("top 10")   → Limit(Selection, 10)
       └─ Optimizer.optimize()
            ├─ PredicatePushdownRule  → predicate pushed into Scan.pushedFilter
            └─ ColumnPruningRule      → unused columns pruned from Scan (from the column flow)
       └─ PgorExpansion.plan()       (no PGOR source — delegates to QueryPlanner.plan())
            └─ LimitExec
                 SelectionExec
                   ScanExec(GorzFileDataSource)
       └─ PhysicalPlan.execute(ctx)  → CloseableBatchIterator
       └─ StdoutSink.drain()         → stdout
```

For a PGOR query `PgorExpansion` clones the plan once per chromosome partition and wraps all
sub-plans in `PartitionedPlanExec`, which dispatches them to a fixed thread pool and merges
output in genomic order.

---

## Roadmap and Current Status

Tracked in `docs/gornew-slices.md`. Three tracks:

| Track | Goal | Slices |
|---|---|---|
| A — Script & Parser Parity | Existing GOR scripts run unchanged | 9–13 (complete) |
| B — Native Engine Maturity | Performance and format parity, no old-engine fallback | 14–17 (complete) |
| C — Beyond Old GOR | Statistics optimizer, vectorized expressions, range pushdown | 18–20 (see below) |

### Track C status

Measured against the code as it stands, on a million rows, before building any of it:

- **Range pushdown (slice 20): done.** `SupportsRangePushdown` is on the GOR, GORZ and Arrow
  sources and `ScanExec.executeFrom` uses it; a PGOR partition of a file gornew reads itself is
  that chromosome of the native source. `ChromBoundedIterator` is left only for files read through
  old gorpipe's drivers (BAM, VCF, ...), whose iterators seek but cannot stop at a chromosome's end.
- **Vectorized expressions (slice 19): comparison done, arithmetic not worth it yet.** WHERE goes
  through each model's `FilterKernel` and costs what the scan costs. Four chained arithmetic CALCs
  add 51 ms CPU under the line model, 163 ms under heap and 209 ms under Arrow; of Arrow's, most is
  results made on the heap and copied into Arrow vectors, and a chained CALC mixing a heap result
  with an Arrow column falls off the dense path. An arithmetic kernel per model would win back at
  most that, so it waits until a query needs it.
- **Statistics optimizer (slice 18): not applicable as planned.** Join reordering does not apply:
  JOIN is a positional merge of two genomically ordered inputs with no build side, and the left
  side decides the output's columns and order, so swapping sides changes the answer. Pruning PGOR
  partitions of chromosomes a file does not hold saves what opening them costs — 40 ms for the
  two dozen empty partitions of a one-chromosome local file — since the native readers seek each
  chromosome through the index. Worth revisiting for object storage, where an open is a round trip.
