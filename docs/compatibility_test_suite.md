# GOR Compatibility Test Suite

The `:compat` module is a black-box, end-to-end test suite for the GOR query
language. Every case is a GOR query plus an expected output. It never reaches into
engine internals, and it is independent of the unit and integration suites: its own
Gradle module, depending on `:gortools` and `:model` only, never on `:test`.

How to run it, add cases and handle failures: [compat/README.md](../compat/README.md).
What it has turned up so far: [compat/FINDINGS.md](../compat/FINDINGS.md).

## Purpose

The suite answers two questions and keeps them apart.

- **Is GOR correct?** The *spec* tier: hand-written cases whose expected output is
  derived from the documentation, or from a reviewed judgement where the
  documentation is silent, and cites its source.
- **Did GOR change?** The *baseline* tier: machine-generated cases spanning the
  command, flag, function, input-source and macro surface. Their outputs are
  committed and diffed on every run.

One corpus cannot answer both. A captured output says what the engine does, not
what it should do. So baselines are change detectors, not correctness claims;
correctness lives in the spec tier.

## Decisions

| Decision | Why |
|---|---|
| Two tiers, spec and baseline | A reviewed golden answers "is this correct"; a captured baseline answers "did this change" |
| Change detection is a committed baseline, not a second engine at test time | No dual classpath or artifact download; diffing against committed output gives the same signal |
| Baseline breadth is generated, not hand-written | Hand-authoring stops at hundreds of cases. Command × flag × function coverage is only reachable by generation |
| Generated cases and their outputs are both committed, one file per command | A behaviour change arrives in the pull request as the actual before/after output, which is what makes accepting it reviewable |
| Separate `:compat` module, run in-JVM through the public API | Separation is enforced by the dependency graph (a boundary test fails if `:test` creeps in), and in-JVM keeps a corpus of about a thousand cases to about a minute |
| Coverage never gates | A suite gated on a coverage ratio fills with single-token assertions. Coverage and surface completeness are printed as diagnostics instead |
| Baselines move only by a person on a workstation | `:compat:accept` refuses to run in CI and reports how many cases changed |

## What fails a build

- a spec case whose output no longer matches
- a baseline case whose output differs from its committed baseline
- a lint violation (for example a query using the clock, randomness or build identity)
- a stale inventory or generated corpus, meaning the language surface changed
  without `:compat:inventory` / `:compat:generate` being rerun
- a baseline case with no committed output

Nothing else. `./gradlew :compat:report` prints surface coverage, exclusions and
the documentation cross-check on every run; that report is the worklist for new
cases.

## CI

`:compat:test` runs as part of the root `./gradlew test` in the GitHub Actions
`build.yml` workflow. It needs neither the test-data submodule nor integration
secrets, since the module generates its own fixtures.

`compat-nightly.yml` runs the expensive half: daily, the coverage-guided mutation
and grammar-fuzz generators followed by a crash scan that fails only on a new kind
of internal crash, plus coverage and the branch worklist as artifacts; weekly, PIT
mutation testing of the core engine packages. GitHub runs a workflow, scheduled or
started by hand, only once its file is on the default branch, so it first runs
after this branch is merged to `main`.

## Current state and open work

- Every reachable command and every function that does not read the clock or the
  machine has spec cases, and about 70% of command flags appear
  in one. Some 1 300 spec cases, about 1 100 baseline cases (generated, and
  hand-written "pinned" cases for branches whose output could not be derived).
- In code that defines query behaviour, the corpus takes about 58% of the
  branches (`:compat:branchWorklist`). `:model`'s core classes are the weakest
  large area, at about a third.
- Spec cases were written from the documentation or by hand before running; where
  the engine disagreed and the case was right, the case pins the engine
  (`source: review`) and states the correct answer. Those disagreements — wrong
  statistics, joins that miss matches, GORZ column compression and Parquet
  pushdown that change data, crashes — are listed in
  [FINDINGS.md §2](../compat/FINDINGS.md). Five fix branches are open for the
  first batch (ENGKNOW-4388 … 4392); when they land, the cases that pin those
  defects change to the correct answers.
- Where the correct answer is derivable, a pinned defect also carries it as a
  `correct` block with the FINDINGS section in `knownDefect` (69 cases so far).
  The spec profile (`-PcompatProfile=spec`) judges those cases by the correct
  answer, which is the profile to judge another implementation in.
- The suite can run another implementation as an external program
  (`:compat:engineRun`, or `:compat:test -PengineCommand=...`). Every difference
  must be a named presentation rule or a committed exception. The gorpipe command
  line over the whole corpus needs three rules and no exceptions; see the README.
  What a pass then proves is bounded: about 58% of the reference engine's
  behaviour branches, a single small fixture set, and, where the documentation is
  silent, agreement with this engine's choice rather than correctness.
- Not yet done: sampling real queries to weight the suite toward what users run.
  The plan: take query text (not results) from the query-service logs over a
  period, strip literals that can carry identifiers (sample ids, accession
  numbers, file paths under project folders) before the text leaves the
  production boundary, aggregate to command, flag and function frequencies, and
  use those counts to order the worklist. Raw production queries must not be
  copied into fixtures: they can contain patient identifiers.

Run `./gradlew :compat:report` for current counts rather than trusting any number
written into a document.
