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

The nightly generators (coverage-filtered mutants and grammar fuzz,
`:compat:generateNightly`) and `:compat:coverageReport` exist but are **not
currently scheduled** in any CI workflow.

## Current state and open work

- Every reachable command but one (`IHE`), and every function except those that
  read the clock or the machine, has at least one spec case; `:compat:report`
  prints this as the `CORRECT` line. Below that, about 70% of command flags and
  55% of input-source flags appear in a spec case; the rest are reached only by
  baselines. Somewhat over half of spec cases are `source: docs`:
  the expectation follows from the documentation. The rest are `source: review`:
  derived by hand where the documentation is silent, or read from the source where
  a command or function has no page at all. A `review` case taken from the source
  shows the engine is consistent with itself, not that it is right. Most
  expectations were written before the query was run; the exceptions are cases
  split out of a disagreement after the fact, and error messages, which are pinned
  from the engine once the error itself was expected.
- About 80 baselines record only an error. About half are the documented answer
  (flags that exclude each other, a bare invocation of a command that requires
  arguments). The rest are fixture gaps still open: JOIN's segment and stop flags
  on point fixtures, CSVSEL/CSVCC options that need a VCF-style bucket fixture,
  four flags GOR declares and then rejects (`-c`, `-g`, `-q`, `-w`), and a few
  others.
- Writing those spec cases found engine output that is wrong without failing —
  permutation p-values in GAVA, BETAC, GTLD's D′, COLLECT's variance, REGRESSION
  on its default input encoding, joins that silently miss matches (JOIN `-rstop`,
  VARJOIN's default span), grouping that crosses chromosomes under `-ordered`,
  among others — and many documentation errors.
  They are pinned and listed in [FINDINGS.md §2](../compat/FINDINGS.md), and need
  decisions, not more cases.

Run `./gradlew :compat:report` for current counts rather than trusting any number
written into a document.
