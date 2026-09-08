# gornew Benchmark Suite

Measures what a query costs, under every row model and over data with different
shapes. Depends on `:gornew` only — never on `:test`, so nothing of the test
harness is inside the measurement.

The number this suite treats as evidence is **heap allocation per run**. It is
reproducible to a fraction of a percent, so a change in it is a real change in
what the engine does. Wall time is printed and recorded alongside, but it is
advisory: its spread across iterations is routinely wider than the differences
being compared.

## Commands

```bash
./gradlew :bench:generate   # build the datasets under build/data
./gradlew :bench:run        # measure everything, print the table
./gradlew :bench:report     # measure and compare against the committed baselines
./gradlew :bench:accept     # re-record the baselines
./gradlew :bench:test       # fast smoke: corpus loads, cases run, models agree
```

Every task takes overrides:

```bash
./gradlew :bench:run -Dbench.rows=20000 -Dbench.iterations=1 -Dbench.warmup=0
```

| property | default | meaning |
|---|---|---|
| `bench.rows` | 100000 | rows per dataset; the data directory is named after it |
| `bench.warmup` | 1 | unmeasured runs before the measured ones |
| `bench.iterations` | 3 | measured runs; the median and the spread are reported |
| `bench.tolerance` | 0.10 | allocation change `:bench:report` accepts before failing |

## A case

`cases/queries.yml` holds one entry per query shape. The runner expands it into
one measurement per data shape and file format, so the same query is measured
over easy and awkward data rather than over one convenient table.

```yaml
- id: group-gc
  behavior: "grouped aggregation; the skewed shape puts nine rows in ten on one key"
  query: "gor ${DS} | group 1000000 -gc Gene -count"
  shapes: [uniform, skewed, nullheavy]
  formats: [gor, arrow]
```

`${DS}` is replaced with the dataset file. `models` defaults to `[heap, arrow]`,
`render: true` drains through the real TSV sink instead of checksumming cells,
and `parallelism` sizes the executor.

Every case is run under each model it names and **the rows are compared**: a
variant whose models disagree fails the run rather than quietly reporting two
numbers for two different answers.

## The data

Every shape carries the same seven core columns — Chrom, Pos, Ref, Alt, Gene,
Count, Val — so one query runs against all of them and a difference in the
numbers is a difference in the data, not in the query.

| shape | what it probes |
|---|---|
| `uniform` | the easy case: narrow, dense, ASCII, evenly spread keys |
| `wide` | 40 columns — per-column overhead, and whether pruning pays |
| `nullheavy` | a third of cells empty — validity bitmaps and the null branches |
| `unicode` | text outside ASCII, the one thing that defeats the byte-for-byte string paths |
| `longstrings` | 200-character values, where cost is bytes rather than rows |
| `skewed` | nine rows in ten on one group key |

Each is materialized as plain text (`.gor`), compressed (`.gorz`) and Arrow IPC
(`.arrow`). The conversions go through the engine's own WRITE, so the fixtures
are exactly what gornew produces — including that a `.gorz` carries no type
information, which is itself part of what its variants measure.

Generation is seeded per shape, so a given row count always produces
byte-identical files and a measurement can be repeated. The datasets are large
and derivable, so they are built rather than committed.

Only chr1..chr9 and chrX are used: those ten names sort the same way numerically
and lexicographically, so no dataset depends on which convention the engine
follows.

## When the report fails

It prints committed versus current allocation per variant and model. Read it.
If it is a regression, fix the engine. If the change is intended, run
`./gradlew :bench:accept` and commit the rewritten baselines, so the
before/after lands in the pull request where a reviewer can see it.

A variant with no baseline is reported `NEW`, not as a failure: a case is added
before its numbers exist, and the fix is to accept.

Baselines are only comparable at the row count they were taken at, which is
recorded in each file; `:bench:report` says so rather than comparing across
sizes.
