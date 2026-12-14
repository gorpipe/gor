# GOR Compatibility Suite

Black-box end-to-end tests over the GOR query language. Every case is a query plus
an expected output. Completely separate from the unit and integration suites: this
module depends on `:gortools` and `:model` only, never on `:test`.

Findings from building the suite — defects fixed, behaviour pinned but not
decided, and surface deliberately not reached — are kept in
[FINDINGS.md](FINDINGS.md). Add to it when the suite turns something up, rather
than leaving it in a commit message.

## The two tiers

| | SPEC | BASELINE |
|---|---|---|
| Written by | a person | a generator |
| Expected output | inline in the case | in `baselines/<category>/<feature>.out` |
| Source of truth | documentation, or human review | the previously committed output |
| Answers | "is this correct?" | "did this change?" |

A spec case is a claim about correct behaviour and must cite where the expectation
came from. A baseline case records what the engine currently does, so that a change
cannot pass unnoticed.

## Commands

```bash
./gradlew :compat:test        # run everything; fails on a spec break or unaccepted diff
./gradlew :compat:generate    # regenerate baseline cases from the registry and docs
./gradlew :compat:accept      # re-record baseline outputs (never runs in CI)
./gradlew :compat:inventory   # regenerate inventory/surface.json
./gradlew :compat:report      # print coverage and documentation diagnostics

# Measurement (report only; never gates a build)
./gradlew :compat:test :compat:coverageReport   # JaCoCo over :gortools and :model
./gradlew :compat:branchWorklist                # behaviour code ranked by branches never taken
./gradlew :compat:mutationReport -PpitTargets='gorsat.Analysis.TopN*'   # PIT: would a change be caught?
./gradlew :compat:crashScan                     # run every case; fail on a new kind of internal crash

# Another implementation (see "Running another implementation")
./gradlew :compat:engineRun -PengineName=... -PengineCommand='... {query}'
./gradlew :compat:test -PcompatProfile=spec     # judge known defects by their correct answers
```

## When the build fails

**A spec case failed.** The engine no longer does what the case says it should.
Either it is a regression, or the case is wrong — the citation tells you which to
trust.

**A baseline diff.** The failure shows committed versus current output. Read it. If
it is a regression, fix the engine. If the change is intended, run
`./gradlew :compat:accept` and commit the rewritten baselines, so the before/after
lands in the pull request where a reviewer can see it.

**The corpus or inventory is stale.** A command gained or lost a flag. Run
`:compat:generate` then `:compat:accept`, and commit both.

## Adding a spec case

Add an entry to `cases/spec/<category>/<feature>.yml`:

```yaml
- id: cmd.join.snpsnp_basic
  tier: spec
  mode: exact
  source: docs
  cites: ["documentation/src/command/JOIN.rst"]
  query: "gor ${ROOT}/left.gor | join -snpsnp ${ROOT}/right.gor"
  expected: |
    <real tab-separated output>
```

Expected blocks use real tab characters. `./gradlew :compat:report` prints which
surface has no case yet — that is the worklist — and, on its `CORRECT` line, how
many commands and functions have a spec case at all.

Lint rejects two kinds of spec case that look like checks but are not:

- an `errorContains` that the query itself contains. Engine messages quote the
  failing step, so `errorContains: "INVSTUDENT"` matches any failure of a query
  calling INVSTUDENT. Pin the part of the message that explains the error.
- a feature (`cmd.join`, `fn.abs`, `pgor`) whose spec cases all expect an error or
  an empty result. Those are worth pinning, but next to at least one case that
  shows the engine computing something.

Binary inputs (BAM, CRAM, bgzipped VCF, GORZ) cannot be written inline. Put them
under `data/` and name them with `contentFile` instead of `content`; they are
copied byte for byte. `data/formats/make.sh` rebuilds the current ones from the
synthetic text sources beside them. An index beside an input the query names
(`.bai`, `.crai`, `.tbi`, `.fai`) counts as referenced.

**Write the expectation before you run the query.** Derive it from what the
documentation says the command does, then run it. If the two agree you have a
spec case; if they disagree you have a finding, and the case tells you which of
the engine and the documentation to trust. Recording the output first and calling
it an expectation produces a baseline case wearing a spec case's clothes.

That is not theoretical. COLUMNSORT was asserted this way, the derived expectation
did not match, and the command turned out to be discarding the columns it was
asked to move — in six commands, not one. Three earlier findings came the same
way, including the `-ic` column name that two documentation pages had wrong.

When a case turns up a defect or an oddity worth someone's decision, record it in
[FINDINGS.md](FINDINGS.md) with the case id, so the finding outlives the pull
request that produced it.

Where the documentation genuinely leaves something open — whether POSOF counts
from zero, how ROUND breaks a tie — say so in `behavior` and pin the engine's
answer deliberately. That is still worth asserting, because it is compatibility
surface either way; it just is not a claim the documentation supports.

## Pinned cases

`cases/pinned/` holds hand-written cases of the baseline tier: a query that reaches
a branch the corpus never took, where no expected output could be derived
independently (an undocumented behaviour, an error path whose message is the only
observable). They have no `expected` block; `:compat:accept` records their output
in `baselines/` like a generated case, and the build fails if it changes. They are
change detection, not a claim of correctness, and say in `behavior` which source
lines they reach. Prefer a spec case whenever the answer can be derived.

The generators own `cases/baseline/` and delete anything there they did not write;
`cases/pinned/` is never touched by them.

## Measuring what the suite catches

Coverage says what code a case runs, not whether a wrong result would fail it, so
three tools look from different sides. None of them gates a build.

- **`branchWorklist`** ranks the engine's behaviour code by branches the corpus
  never takes, naming the lines. Generated code and the equality methods Scala
  writes for a case class are left out; together they were about 40% of the raw
  branches in that code, and two thirds of those in the analyses. Use it to pick the next cases to write.
- **`mutationReport`** runs PIT: it makes small changes to the engine (a flipped
  comparison, a removed call) and reports the ones no case notices. Scope it with
  `-PpitTargets`; the first coverage pass over the whole suite takes about 8
  minutes, after which each mutant runs only the cases that reach it.
- **`crashScan`** runs every case and fails if a query ends in an internal crash
  (a NullPointerException, an index out of bounds, a Scala MatchError, an
  exception with no message) whose signature is not in
  `inventory/known-crashes.txt`. Each line there is an engine defect; remove it
  when the defect is fixed. `-Precord` rewrites the list.

The nightly workflow (`.github/workflows/compat-nightly.yml`) runs the mutation
and grammar-fuzz generators and then the crash scan daily, and PIT over the core
packages weekly, uploading the reports as artifacts. It runs only once the file
is on the default branch.

## What the generators produce

- **Flag matrix** — one case per command flag, plus a bare invocation per command
  so the 32 commands that declare no flags are covered too.
- **Function matrix** — one case per registered CALC function, with arguments built
  from the function's signature (`String:Int2String` becomes `FN('a',1)`), unless
  `inventory/function-args.yml` gives arguments the function can actually use (a
  date function given `'a'` only records a parse error). A predicate is called as
  `IF(f(...),1,0)`, since CALC cannot hold a bare boolean, and trigonometric
  results are recorded through `FORM(…,1,12)`, since they differ by platform in
  the last bit.
- **Input source matrix** — a bare invocation plus one case per flag for each input
  source. Every query begins with one, and `GOR` alone declares 23 flags.
- **Macro matrix** — a bare invocation plus one case per flag for each macro. A
  macro expands into a script rather than running as a pipe step, so it leads the
  query and neither of the matrices above could reach one.
- **NOR context** — one case per command that is valid in a NOR query as well as a
  GOR one. NOR is a second execution context, not a variation: rows carry synthetic
  position columns, some commands are refused outright, and others take different
  arguments. Most commands accept NOR; `:compat:report` gives the current count.
- **Doc harvest** — self-contained snippets lifted from `documentation/src`.
- **Nightly only** (`:compat:generateNightly`) — mutants and grammar-fuzz cases.
  Mutants are filtered by coverage feedback: each candidate runs under the JaCoCo
  agent and is kept only if it reached a probe nothing had reached, which is why
  the nightly run keeps about 109 of 500 rather than all of them. Without the
  agent the filter is skipped and generation says so.

## Curated inputs the generators need

The registries do not carry everything a runnable case needs, so three files supply
the rest. Each is curated deliberately; nothing here is guessed.

- `inventory/flag-values.yml` — sample values for value-taking flags. Most entries
  come from the flag's documented argument name (`-gc cols` is a column), one
  curated value per argument kind. A flag with no entry is reported in
  `inventory/gaps.txt` rather than turned into a broken case.
- `inventory/command-args.yml` — per-command positional arguments and required
  companion flags. `GROUP` takes a bin size where a file would be wrong, and `JOIN`
  rejects any invocation with no join type.
- `inventory/input-source-args.yml` — the same, for input sources, whose arguments
  vary more: `GOR` wants a file, `GORROW` a position, `NORROWS` a row count.
- `inventory/macro-args.yml` — the same, for macros.
- `inventory/function-args.yml` — argument lists for CALC functions whose
  per-type samples are not valid input.
- `inventory/known-crashes.txt` — internal-crash signatures already known, so the
  crash scan fails only on a new one.
- `inventory/exclusions.yml` — surface deliberately left uncovered, each entry with
  a reason. Every generator reads this file, so leaving out a command (`cmd.CMD`),
  a function (`fn.SYSTEM`), an input source (`is.SQL`) or a macro
  (`macro.PARTGOR`) means writing down why. `CMD` and `SQL` exist as both a pipe
  command and an input source, and each needs its own entry. A single generated
  case can also be named — `case.cmd.king.flag_sym` — for when one case is
  unstable and the command around it is fine.

Beyond a positional argument, a command entry may also carry `requiredFlags` (a
companion flag the command refuses to run without), `source` (a fixture of a
different shape), `needsReference` (write the synthetic chromSeq build into the
case root), `nor` (run it as a NOR query) and `norPositional` (a different
positional in NOR — `GROUP` takes a bin size in GOR and none in NOR).

## Fixtures

`Fixtures.canonicalInputs()` generates every input the corpus uses, so the module
depends on no test data submodule. A generated case attaches only the fixtures its
finished query actually names.

| Fixture | Shape | For |
|---|---|---|
| `left.gor`, `right.gor` | Chrom, Pos, Ref/Alt or Gene | the default sources |
| `segments.gor` | Chrom, bpStart, bpStop | segment commands |
| `pheno.tsv` | PN, Sex, Age | NOR-side sources |
| `reads.gor` | Flag, MAPQ, CIGAR, SEQ, QUAL, iSize, mrnm, mpos | BASES, CIGARSEGS, VARIANTS, BAMFLAG, PILEUP |
| `pvalues.gor` | Chrom, Pos, PVal | ADJUST |
| `buckets.gor`, `markerbuckets.gor` | bucket, values, af (+ Ref/Alt) | CSVSEL, CSVCC, KING, KING2, QUEEN, GTTRANSPOSE, REGRESSION, GTLD |
| `tagbuckets.tsv`, `tagsel.tsv`, `tagsel2.tsv`, `tagpairs.tsv`, `pheno-cc.tsv` | tag relations | the same family's positional arguments |
| `genotypes.gor`, `coverage.gor`, `markers.gor`, `pedigree.tsv` | per-sample PN/GT and friends | GTGEN, PEDPIVOT, GTTRANSPOSE |
| `prgenotypes.gor`, `prcoverage.gor` | PL triplets and depth | PRGTGEN |
| `refvariants.gor` | Ref agreeing with the synthetic build | VERIFYVARIANT |
| `gavavariants.gor` | gene, pos, ref, alt, pn, callcopies, phase, score | GAVA |
| `steps.yml` | a gor dialog holding analysis steps | PIPESTEPS |

A command needing a shape the default fixture lacks names its file through a
`source` entry in `inventory/command-args.yml`. Every requirement in that file was
established by running the command and reading what it complained about, not
assumed.

## Keeping baselines meaningful

A baseline that changes on its own is worse than no baseline: it teaches reviewers
to approve baseline diffs without reading them. Three mechanisms prevent it, and
each catches what the others cannot.

- **Root canonicalisation.** The project root is a fresh temp directory per run, so
  `CaseRunner` puts `${ROOT}` back wherever it appears in output — including in
  engine error messages, which quote paths freely.
- **A static screen.** `CaseLint` rejects queries using the clock, randomness,
  machine identity, JVM state (`MAXMEM`, `OPENFILES`) or build identity
  (`GORVERSION` embeds the git SHA). These are stable within one process, so only a
  list can catch them.
- **A runtime probe.** `CaseStability` runs each candidate three times — two roots
  of different path length, then a repeat — and drops it if the outputs differ.
  `PIPESTEPS` reports the *length* of a path, which no list would have predicted,
  and `KING -sym` emits its pair rows in a nondeterministic order, which two runs
  agree on about half the time. Three runs make such a case likely to be caught
  rather than certain to be; one that slips through fails the next run, which is
  noisy but never silent. Drops are recorded in `inventory/unreproducible.txt`, and
  each is a finding about the engine.

Every case also runs under a time bound (20s by default,
`-Dcompat.caseTimeoutSeconds`). A query that never returns records a timeout rather
than wedging CI.

## Running another implementation

The suite can judge any GOR implementation that runs as a program, not only the
engine in this repository. Two things make that possible.

**An engine adapter.** `CommandEngine` runs each case's query through an external
command and parses what it prints. Describe the command with a template:
`{query}` (one argument), `{root}` (the project root holding the fixtures),
`{cache}` and, through `-PengineConfig`, `{config}`. The child process gets only
`PATH`, `JAVA_HOME`, `HOME`, `LANG`, `LC_ALL`, `TMPDIR` and `USER`. A non-zero exit
is an error; the error message is whatever the engine prints on stderr
(`-PengineDialect=plain`), or, for this repository's command line
(`-PengineDialect=gorpipe`), the text under its `==== ... Error ====` banner.

```bash
./gradlew installDist
./gradlew :compat:engineRun -PengineName=gorpipe -PengineDialect=gorpipe \
  -PengineCommand="$PWD/gorscripts/build/install/gorscripts/bin/gorpipe {query} -gorroot {root} -cachedir {cache}" \
  -PengineConfig="-config {config}"
```

`engineRun` runs the whole corpus in parallel (`-PengineThreads`, a 20 s
timeout per case by default, `-PengineFilter` for an id substring) and writes
`build/reports/engine-run-<name>.txt`. Every difference must be explained, either
by a named rule in `CommandEngine` or by a line `<case id> <reason>` in
`inventory/engine-exceptions/<name>.txt`; it fails on any other, and reports
exceptions that no longer differ. The same `-PengineCommand` properties also run
`:compat:test` itself against the program.

The rules, each a way the gorpipe command line prints the same answer differently
from the in-process engine, and nothing more:

- **NOR position columns.** A NOR result is printed with a `#` header and without
  `ChromNOR`/`PosNOR`; expected outputs are compared with those two columns
  dropped.
- **PARTGOR debug lines.** `splitSize`/`targetGroupSize` lines before the header
  are not output.
- **Error decoration.** The command line wraps an error: "Command X in pipe step
  #N has some issues:" before the message, the context again after it, and for
  an internal crash "Unexpected error ..." and a stack trace. An expected error
  matches when every one of its lines appears, in order.

The whole corpus through the gorpipe command line explains every difference with
these three rules and no exceptions.

**Correct answers.** A spec case pins what the engine does, and where that is a
known defect it says so in `behavior`. Such a case may also carry the answer it
*should* give:

```yaml
  expected: |            # what this engine does today
    ...
  knownDefect: "2.19"    # the FINDINGS.md section describing the defect
  correct:
    mode: exact          # or error, with errorContains
    expected: |
      ...
```

The two come together (the lint enforces it), and `correct` is derived from the
cited documentation, never from running an engine. The default profile judges by
`expected`, so this engine passes. `-PcompatProfile=spec` judges by `correct`, so
this engine fails exactly those cases and an implementation that fixed the defect
passes them. Judge a new implementation in the spec profile; behaviour the
documentation leaves open has no `correct` block and is still judged by
`expected`, which is the reference engine's choice.

**Numeric tolerance.** `-PcompatNumericTolerance=1e-9` compares two cells that
both read as floating point (a decimal point or an exponent) by relative
difference; integers, text, the header and the row count stay exact, and NaN or
Infinity match only themselves. Off by default.

## What gates, and what does not

Gates: a failing spec case, an unaccepted baseline diff, a lint violation, a stale
inventory, or a baseline case with no committed output.

`./gradlew :compat:report` splits each surface gap into what is excluded on
purpose and what is still reachable, because most of what remains is the former
and one combined number reads as far more outstanding work than there is. It
counts NOR coverage separately: a command covered in GOR is not thereby covered
in NOR.

`./gradlew :compat:marginalCoverageReport` answers a different question — what the
corpus adds *on top of* the unit tests, which is a much smaller number than its
own coverage and the honest one to quote.

Does not gate: code coverage, surface completeness, or the documentation
cross-check. All are printed on every run as diagnostics. The suite this replaced
gated on a coverage ratio, and 35% of its cases responded by asserting a single
token.
