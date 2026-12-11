# gornew Benchmark Suite

Measures what a query costs — memory and time — under every row model and over
data with different shapes. Depends on `:gornew` and, because the old engine is
one of the models, on `:gortools` and `:model`. Never on `:test`, so nothing of
the test harness is inside the measurement.

Each measurement reports:

| column | what it is |
|---|---|
| `heap MB` | bytes allocated by one run, across every thread it used — the **minimum** across iterations |
| `heap+/-` | how much the allocation figures varied, so contamination is visible |
| `wall ms` | median elapsed time |
| `min ms` | fastest elapsed time |
| `cpu ms` | median CPU time summed over every thread — beside wall time, this is what shows whether a parallel query uses its threads |
| `arrow MB` | peak off-heap held by the Arrow allocator |

**Memory is the figure the suite gates on.** It is reproducible to a fraction of
a percent, so a change in it is a real change in what the engine does. At the
default size time is printed and recorded but not compared: a query takes tens of
milliseconds, mostly the JVM and the JIT, and its spread across iterations is
routinely wider than the differences being measured. The timing tier (below)
runs long enough for time to be compared.

Allocation is taken as the *minimum* across iterations rather than the mean.
It is read from the JVM's total over every thread, exited ones included
(`getTotalThreadAllocatedBytes`), which is what makes the old engine's reader
thread, its PGOR partition threads and gornew's executor pool countable at all.
Sampling the live threads instead missed any thread that started and exited
between two samples, and with it most of what a PGOR cost. The total also counts
a background thread another case left running — and contamination only ever
adds, so the smallest observation is closest to the query's own cost.

The old engine gets an empty cache directory for every run. It keeps what a PGOR
partition or a CREATE produced and answers the same query again from there, so
without that every measured PGOR read back what the warm-up had computed.

## Commands

```bash
./gradlew :bench:generate   # build the datasets under build/data
./gradlew :bench:run        # measure everything, print the table
./gradlew :bench:report     # measure and compare against the committed baselines
./gradlew :bench:accept     # re-record the baselines
./gradlew :bench:test       # fast smoke: corpus loads, cases run, models agree
./gradlew :bench:timing     # the timing tier: measure and compare, CPU time included
./gradlew :bench:acceptTiming  # re-record the timing tier's baselines
```

## The timing tier

`:bench:timing` (`-Dbench.tier=timing`) runs the cases marked `timing: true` at a
million rows, over their uniform and wide shapes as `.gor` and `.gorz`, against
baselines of their own in `baselines/timing/`. At that size a query runs for
seconds rather than milliseconds, so CPU time is compared as well as allocation:
a variant regresses when its CPU time is more than `bench.cpuTolerance` (30%)
*and* `bench.cpuFloorMs` (50 ms) over its baseline. The tolerance is wide on
purpose — even at a million rows a run on a shared machine moves by a tenth —
so what it catches is a step change, not drift. CPU time rather than wall time,
as it is what the engine spends, whatever the machine is doing besides; the
timings are taken on whatever machine records the baselines, so re-record them
there before comparing.

Every task takes overrides:

```bash
./gradlew :bench:run -Dbench.rows=20000 -Dbench.iterations=1 -Dbench.warmup=0
```

| property | default | meaning |
|---|---|---|
| `bench.rows` | 100000 | rows per dataset; the data directory is named after it |
| `bench.warmup` | 1 | unmeasured runs before the measured ones |
| `bench.iterations` | 3 | measured runs; the median and the spread are reported |
| `bench.tolerance` | 0.10 | relative allocation change `:bench:report` accepts |
| `bench.floorMb` | 8 | absolute allocation change it accepts, whatever the percentage |
| `bench.only` | — | comma-separated case ids to run, instead of the whole corpus |
| `bench.tier` | — | `timing` for the timing tier: a million rows by default, the timing cases, CPU time gated |
| `bench.cpuTolerance` | 0.30 | relative CPU time change the timing tier accepts |
| `bench.cpuFloorMs` | 50 | absolute CPU time change it accepts, whatever the percentage |

A regression has to breach both the tolerance and the floor. The floor is there
because the same query in two JVMs can differ by a few megabytes with no change
to the engine: the JIT's escape analysis eliminates some allocation in one run
and not in the other. That is invisible on a 300 MB figure and is most of an
8 MB one, so a percentage alone would gate on noise.

## A case

`cases/queries.yml` holds one entry per query shape. The runner expands it into
one measurement per data shape and file format, so the same query is measured
over easy and awkward data rather than over one convenient table.

```yaml
- id: group-gc
  behavior: "grouped aggregation; the skewed shape puts nine rows in ten on one key"
  query: "gor ${DS} | group 1000000 -gc Gene -count"
  shapes: [uniform, skewed, nullheavy]
  formats: [gor, gorz, arrow]
  models: [heap, arrow, oldgor]
```

`${DS}` is replaced with the dataset file. `models` defaults to `[heap, arrow]`,
`render: true` drains through the real text sink instead of reading cells, and
`parallelism` sizes the executor.

The `awkward` shape has the cells real files have and generated ones do not:
`NA`, lists such as `3,4`, padded cells, `inf` and `NaN` in the number columns,
empty and padded Genes, bytes that are not UTF-8, CRLF line ends, and no
`##types` line. Every model reads each variant, old gorpipe included, and their
outputs are compared, so a case run over it is a parity check as much as a
measurement. It is on the cases both engines answer over such cells; a query that
reads `Count` as a number in an expression fails on `NA` in both, and is not.

A case marked `timing: true` is also in the timing tier.

A case may also carry `seeks`, a list of genomic ranges. The query then runs
once per range with `${RANGE}` bound to each, all inside one measured iteration
and one session — a workload of lookups against a file rather than one query in
isolation, which is the only way the difference between seeking and reading the
whole file shows up.

## The models

| model | what it is |
|---|---|
| `heap` | gornew's default column vectors |
| `arrow` | gornew on Apache Arrow buffers |
| `oldgor` | the old engine, driven the way the command line drives it — `PipeOptions`, `CLISessionFactory`, `PipeInstance` |

`oldgor` is the reference point: an old row is a text line with column offsets,
so reading a cell means materializing it. Without `render`, every cell is read
through `Row.colAsString`, the old model's own accessor and the honest
counterpart to gornew reading a typed column vector; with it, the rendered lines
the engine hands out are drained, which is what the command line does. The old
engine has no Arrow reader, so `.arrow` variants are measured under the gornew
models only.

Every case is run under each model it names and **the rows are compared**. A
disagreement between gornew's own models fails the run — two numbers for two
different answers are worse than none. A disagreement between gornew and the old
engine is printed instead of thrown: that is a compatibility finding, and the
suite's job is to surface it, not to hide it behind a green build.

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
(`.arrow`), and every case runs against all three under every model it names.
The conversions go through the engine's own WRITE, so the fixtures are exactly
what gornew produces — including that a `.gorz` carries no type information,
which is itself part of what its variants measure: every column of a `.gorz`
reads back as text, so the typed paths are not exercised and gornew refuses
arithmetic that old gorpipe would coerce. The `calc` case therefore computes on
`Pos`, the one column typed from its name in every format.

`pgor-group` is partitioned by chromosome in every format: a file gornew reads
itself is split over its own reader, a chromosome at a time.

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
