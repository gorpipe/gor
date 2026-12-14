# Findings from building the compatibility suite

Everything the suite turned up while the corpus was being built: defects that were
fixed, behaviour that was pinned but left alone, and limitations of the suite
itself. Kept here rather than scattered across commit messages and tickets so the
open items stay findable.

Each entry says where the evidence lives. A **case** is a spec case that fails if
the behaviour changes — those are the entries that cannot rot silently.

---

## 1. Defects found and fixed

All on branch `ENGKNOW-3780-gor-engine-defects`, tracked by
[ENGKNOW-3780](https://genedx.atlassian.net/browse/ENGKNOW-3780) except where noted.
None of them altered a query that already worked, with the single exception of
COLUMNSORT, which is called out below.

| # | Defect | Evidence |
|---|---|---|
| 1.1 | `COLUMNSORT`/`COLUMNREORDER` **discarded the columns they were given** when fewer than three were named, duplicating the position columns as `Chromx`/`Posx` instead. `Select.parseArguments` replaced the caller's selection rather than prepending to it, and the exclusion set still held the discarded columns so they vanished from the remainder too. **Reached six commands** — also `HIDE`, `SELECT`, `TRYHIDE`, `TRYSELECT` — found by fixing two and watching 11 baselines move. This is the only change on the branch that alters output of queries that previously ran clean. | `cmd.columnsort.moves_named_columns_to_the_front` |
| 1.2 | `INVSTUDENT` **hung forever** on a probability outside `[0,1]`: colt's root finder never converges, so the query never returns and takes its worker with it. Tracked separately by [ENGKNOW-3776](https://genedx.atlassian.net/browse/ENGKNOW-3776); the fix that shipped is main's (#182), which also rejects a probability of 0 and a degrees-of-freedom below 1, and supersedes the branch's version. | `fn.invstudent.rejects_probability_above_one` |
| 1.3 | `LEFTWHERE` **crashed** with `tail of empty list` when the named column was the last one, and — once that was fixed — emitted a row with a trailing tab, one column wider than its own header. The line also sliced the header *string* using column indices. | `cmd.leftwhere.last_column_leaves_nothing_to_blank` |
| 1.4 | `GAVA -usePhase` was documented and implemented but **absent from the declaration**, so every invocation using it was rejected. | `cmd.gava.usephase_is_accepted` |
| 1.5 | `GAVA` **crashed** with a bare `ArrayIndexOutOfBoundsException` on an input narrower than the fixed column positions it falls back to. | `cmd.gava.narrow_input_is_rejected_not_crashed` |
| 1.6 | `GTLD`'s rejection message named `-sumLD`/`-calcLD`, **which are not flags of any command** — the registry has `-sum`/`-calc`. Anyone following the message failed again. | `cmd.gtld.rejection_names_the_real_flags` |
| 1.7 | `JOIN.rst` and `VARJOIN.rst` documented `-ic` as adding "a column named **overlap**"; the engine appends `OverlapCount`. A column name is compatibility surface. | `cmd.join.ic_adds_an_overlap_column` |
| 1.8 | The previous compatibility suite **had never compiled** — it imported `com.networknt.schema`, which was on no configuration, so `:gortools:test` did not build where it lived and its 1087 cases had never run. It existed only in an unpushed local commit and never reached `origin/main`. | Removed in the first commit of the engine branch |

---

## 2. Open — pinned, not fixed

Behaviour the suite now asserts, where a change would be caught, but which nobody
has decided is correct. **These are the ones worth a decision.**

69 of these cases also carry a `correct` block: the answer derived from the
documentation, judged under `-PcompatProfile=spec` (see the README). Those blocks
were written by hand without running any engine, and then checked against the
five fix branches (ENGKNOW-4388 … 4392) merged together: 32 of them match the
fixed engine's output exactly, 34 cover defects no branch fixes, and in 3 a
branch changes only the error message while the query still fails where the
correct answer has rows. In no case did a fix produce a different answer from
the `correct` block.

The same merge changes the answer of 16 spec cases that have no `correct` block,
most because the documentation leaves them open (`MAP`/`MULTIMAP -not`, `SELFJOIN -h`,
`GROUP`/`GRANNO -h`, `HIDE -sort`, `CSVSEL` thresholds, `SEQ` at a chromosome
start, `VARNORM -seg`, `CATCH`, `MD5`, `MONTHDIFF`/`YEARDIFF` one day short, BAM
`RB`, the NOR short-row error). Those pull requests make the decision; review
them as decisions, not only as fixes.

### 2.1 Silent 32-bit integer overflow — raised on ENGKNOW-3780

```
2147483647 + 1  ->  -2147483648
2147483647 * 2  ->  -2
```

Expression arithmetic wraps rather than promoting or failing. Bounded by
measurement, and the bounds matter: **aggregation does not wrap** (`GROUP -sum` of
two values of 2e9 gives 4e9), a literal of 3e9 is carried at full width, and
mixing in a double promotes correctly. So the exposure is expression arithmetic on
values inside the range whose result leaves it — `calc X Pos*1000000`, or adding
two large integer columns.

Cases: `cmd.calc.integer_arithmetic_overflows_silently`,
`cmd.calc.multiplication_overflows_too`,
`cmd.group.sum_does_not_overflow_at_the_integer_limit`.

### 2.2 Silent non-finite results

`1/0` yields `Infinity` and `0/0` yields `NaN`, both without failing, so those
values travel downstream into whatever consumes the result.

Cases: `cmd.calc.division_by_zero_is_infinity_not_an_error`,
`cmd.calc.zero_over_zero_is_nan`.

### 2.3 Quoting a number silently changes the comparison

```
WHERE Pos > 99     -> both rows      (numeric)
WHERE Pos > '99'   -> no rows        (lexicographic: '100' sorts before '99')
WHERE Pos < '99'   -> both rows      (the opposite answer)
```

The query does not fail. It returns the wrong rows and looks fine — the worst
shape a difference can take. Worth considering whether a quoted literal compared
against a numeric column should warn.

Cases: `cmd.where.unquoted_number_compares_numerically`,
`cmd.where.quoted_number_compares_as_text`,
`cmd.where.quoted_number_reverses_the_expected_answer`.

### 2.4 `SUBSTR` is asymmetric about out-of-range arguments

An end past the end of the string is clamped; a start past it throws. One
out-of-range argument is forgiven and the other is not.

Cases: `fn.substr.end_beyond_the_string_is_clamped`,
`fn.substr.start_beyond_the_string_fails`.

### 2.5 `KING -sym` emits rows in a nondeterministic order

Identical values, different order between runs. Excluded by case id in
`inventory/exclusions.yml` rather than left to a probe that catches it only about
half the time. Worth fixing at source if pair ordering is meant to be stable.

### 2.6 `PIPESTEPS` reports a path's length in its errors

`begin 0, end -1, length 89` — the length of the project root path. Harmless in
itself, but it makes the output environment-dependent, which is why the case had
to be given a real dialog file before it could be pinned at all.

### 2.7 `PRGTGEN` crashes on a malformed likelihood triplet

A comma-separated `PL` value where the separator is `;` by default runs the parser
off the end of the string: `StringIndexOutOfBoundsException`. Same class as 1.5 —
bad data producing an internal exception rather than a message.

### 2.8 `MAP -not` emits rows narrower than its own header

Documented as "Negate condition, i.e. NOTINSET", but it does not negate anything:

```
gor left.gor | MAP -c Ref -not map.tsv

Chrom  Pos  Ref  Alt  Label      <- 5 columns
chr1   100  A    G    alpha      <- 5, and this row matched, so NOTINSET should have dropped it
chr1   200  C    T               <- 4 columns
chr2   150  G    A               <- 4 columns
```

Every row is kept, including the matched one, and the rows that missed the lookup
are emitted one field short of the header. The harm is not cosmetic — a following
step cannot read them:

```
gor left.gor | MAP -c Ref -not map.tsv | calc N len(Label)   ->  ERROR
```

`MAP -not -b` is well formed (a 0/1 column, five fields throughout, though the
matched row still carries the mapped value rather than 1), and `INSET -c Ref -not`
does the sane thing: keeps only the unmatched rows and adds no column.

Not fixed, because the right behaviour is a judgement call — drop the matched rows
as NOTINSET implies, keep them all with the missing value, or reject `-not`
without `-b`. Same family as 1.3, where LEFTWHERE emitted a row one field *too
wide*; that one broke a parse downstream, this one breaks the next pipe step.

Correct behaviour around it is pinned by `cmd.map.drops_a_row_whose_lookup_misses`,
`cmd.map.m_supplies_the_value_for_a_failed_lookup` and
`cmd.inset.not_keeps_only_the_rows_absent_from_the_set`.

### 2.9 Undocumented conventions now pinned

Each of these is a real contract that nothing stated. A change to any would look
like an improvement and break callers silently.

| Convention | Case |
|---|---|
| Chromosomes sort **lexicographically** — `chr10` before `chr2`, `chr9` before `chrX` | `cmd.merge.orders_chromosomes_lexicographically` |
| Reading a source neither validates nor reorders it; the ordering contract belongs to whoever wrote the file | `cmd.gor.does_not_reorder_or_reject_an_unsorted_source` |
| `SORT` does **not** preserve arrival order at equal positions | `cmd.sort.equal_positions_are_ordered_by_the_remaining_columns` |
| `ROUND` breaks ties **upward toward positive infinity**, so `-2.5` gives `-2`, not `-3` | `fn.round.half_way_goes_up`, `fn.round.negative_half_way_goes_toward_positive` |
| `POSOF` counts from **zero**; the documentation never says | `fn.posof.position_is_zero_based` |
| `SUBSTR` starts at zero with an exclusive end — derived from the docs calling `substr(x,2,3)` the middle character of a five-character string | `fn.substr.start_is_zero_based_and_end_is_exclusive` |
| Doubles print in full to `10^7` then switch to scientific notation, and below `10^-3`; `4/2` prints as `2.0`, so comparing against the text `2` fails | `cmd.calc.a_double_at_ten_million_switches_to_scientific_notation`, `cmd.calc.exact_division_still_produces_a_double` |
| Without a reference build, every chromosome is assumed **250,000,000** long | `cmd.group.chromosome_length_falls_back_to_a_default` |
| Aggregate columns appear in a fixed order — `min, max, avg, sum` — regardless of the order the flags were written | `cmd.group.aggregate_columns_are_named_and_ordered_by_the_engine` |
| `NOR` over a nested GOR stream puts the row's own chromosome in `ChromNOR` (`chr1`), where `NORROWS` and file sources give `chrN` | `nested.nor_reads_a_nested_gor_stream` |

### 2.10 `CSVSEL -hide` blacklists values, not tags

Not a defect — the documentation says so plainly — but the flag name reads as if
it took tag ids, and a blacklist of tag ids silently hides nothing at all, since
no tag id ever equals a genotype value. Pinned from both sides so the rule cannot
drift: `cmd.csvsel.hide_blacklists_values_rather_than_tags` asserts what it does,
and `cmd.csvsel.hide_without_tag_is_rejected` asserts that `-hide` without `-tag`
is refused at parse time rather than ignored.

### 2.11 About 400 registered flags are absent from their documentation page

Reported every run by the documentation cross-check, listed in
`inventory/gaps.txt`. Documentation work rather than code, but it is the largest
single gap the suite measures. Phantom flags — documented but not registered —
are at zero after the GTLD and JOIN/VARJOIN fixes.


### 2.12 CREATE references are case-sensitive, but the documentation's example is not

`materializedViews.rst` creates `##GWASsubset##` and reads it back as
`[##gwassubset##]`, twice. The engine rejects that:

```
create ##Sub## = gor a.gor | top 1; gor [##sub##]
->  No reference to virtual file: [##sub##]
```

So the documented example does not run. Either the documentation is wrong, or
references were meant to be case-insensitive the way DEF macro names are (which
`script.def.macro_name_is_case_insensitive` confirms they are). A decision for
someone; until then the engine's answer is pinned.

Case: `script.create.reference_is_case_sensitive_despite_the_docs`.

### 2.13 TOP inside a nested right source restarts at every seek

```
gor a.gor | join -snpsnp -r <(gor a.gor | select 1,2 | top 2 | calc tag 'x')
```

From the start, the nested stream is `chr1:100, chr1:300`, yet `chr2:50` also
matches. ROWNUM in the same position numbers `chr2:50` as 1 rather than 3. Both are
consistent with the nested query restarting wherever JOIN seeks it; that mechanism
is inferred from the output, not read from the code. Either way, the right source
is not the relation the query appears to describe: it depends on where it was
seeked. `nestedStreams.rst` presents seekability as the advantage of nested streams
and says nothing about row-limiting or order-dependent steps inside them. TOP and
ROWNUM are measured; other order-dependent steps are likely affected but untested.

Cases: `nested.top_in_a_seekable_right_source_restarts_at_each_seek`,
`nested.rownum_in_a_seekable_right_source_restarts_at_each_seek`. The ordinary nested
JOIN is pinned separately by `nested.join_reads_a_nested_right_source`.

### 2.14 A dictionary with aliases adds a `Source` column without `-s`

`GOR.rst` describes a source column only under `-s`. Reading a `.gord` whose entries
carry an alias appends one named `Source`, holding each file's alias, with or
without `-s`; `-s name` renames it. A one-column `.gord` (files, no aliases) adds
no column. The engine names a default for it
(`DictionaryTableMeta.DEFAULT_SOURCE_COLUMN`), which suggests it is intended, but
where it is switched on was not traced. Either way, a query written from the
documentation gets a column it did not expect.

Two more details of the same column, from a file that holds several tags:

- For an entry with no alias, `-s` is documented to write the *filename*. The column
  holds the file name without its extension (`multi`, not `multi.gor`).
- With `-nf` the column is not added at all, although `-nf` is documented only as
  switching off row filtering. That happens to match the documentation's reading of
  `-s`, and is the one place where it does.

Cases: `dict.combines_its_files_in_genomic_order`, `dict.f_selects_files_by_tag`,
`dict.ff_reads_tags_from_a_file`, `dict.ff_accepts_a_nested_query`,
`dict.fs_tolerates_an_unknown_tag`,
`dict.f_filters_the_rows_of_a_file_holding_several_tags`, and the `-nf` cases in
`cases/spec/dict/dictionary_nf.yml`.

### 2.15 PGOR inside a nested query is refused with a misleading message

`PGOR.rst` says PGOR cannot be used within nested queries, and it is refused, but
the message treats `pgor` as a file name:

```
gor <(pgor a.gor)  ->  Input source does not exist: pgor
```

Same family as 1.6: the rejection is right, the message sends the user the wrong way.

PARTGOR and PARALLEL, which the documentation puts under the same rule, are refused
the same way. For those two the message is not even stable: the same PARTGOR query
named `partgor` on one run and the inner `<(gor ...)` expression on the next, so the
cases pin only `Input source does not exist`.

Cases: `pgor.is_rejected_inside_a_nested_query`,
`partgor.is_rejected_inside_a_nested_query`,
`parallel.is_rejected_inside_a_nested_query`.

### 2.16 `PGOR -split` cuts chromosomes under GROUP, giving wrong counts

`PGOR.rst`: *"If any of the commands GROUP, GRANNO, RANK, or SORT are present in the
query using binsize other than 1 base, only whole chromosomes (contigs) are used,
avoiding boundary effect issues arising from partition of query range."* With
`-split`, that does not hold:

```
pgor -split 100000000 a.gor | group chrom -count     (three chr1 rows, 100 / 150M / 220M)

Chrom  bpStart  bpStop     allCount
chr1   0        250000000  1
chr1   0        250000000  1
chr1   0        250000000  1
```

Each partition aggregates its own rows and the partitions are concatenated, so a
per-chromosome count comes back as one row per partition. The documented
behaviour would give a single `chr1` row counting 3. The query does not fail, and
the output is well-formed: it looks right. Not measured without `-split`, where the
default comes from the build split configuration:
`pgor.distributive_aggregate_matches_gor` agrees with GOR, but its `chr1` rows are
200 bases apart, so it cannot show whether the default partitioning cuts a
chromosome.

Case: `pgor.split_cuts_a_chromosome_even_under_group`.

### 2.17 BAM rows carry an `RB` tag the file does not hold

`TAG_VALUES` lists a read's optional SAM fields as `TAG=value`. The engine also
appends `RB=<build>`, a reference-build guess made from the header's `AS` field or,
failing that, from the length of chr1 (`BamIterator.prepareAttributes`). For a build
it does not recognise the value is empty, so every row ends in `RB=` — including
reads that have no tags at all. Nothing in the documentation mentions it, and a
query that compares `TAG_VALUES` with the source file sees a tag that is not there.

Case: `format.bam_row_carries_every_sam_field`.

### 2.18 Statistics that return wrong numbers

Found by writing a hand-derived expectation for every command and function, then
running it. Each is pinned as the engine behaves with `source: review`; the case's
`behavior` gives the correct value. None of these fails or warns: the output is
well-formed and looks right.

The correct values for GAVA, BETAC, GTLD's D′, COLLECT `-var` and the REGRESSION
intercept were derived twice, by the case's author and again separately (by
enumeration, the closed-form incomplete beta, Lewontin's formula, a direct
variance and a least-squares fit). The GTLD partition row and the REGRESSION
p-value rest on one derivation plus a reading of the code.

| Surface | Correct | Engine | Case |
|---|---|---|---|
| `GAVA` permutation `pVal` | 3/70 = 0.042857 | 38/70 = 0.542857 — a permutation in which no variant qualifies scores p=0 (`chiSquareComplemented` with df<1) and counts as a hit, so p-values are inflated | `cmd.gava.exhaustive_permutation_pvalue` |
| `BETAC(a,b,x)` | 1 − I_x(a,b), e.g. 0.73828125 | I_x(b,a), 0.05078125: BETA + BETAC ≠ 1 | `fn.betac.is_the_upper_tail_of_beta` |
| `GTLD -calc` D′ when D<0 | Lewontin: −0.6111 | −0.3437: `GTLD.rst` writes max(…) without the signs, and the code follows the page | `cmd.gtld.calc_d_dprime_r_from_unambiguous_haplotypes` |
| `GTLD -calc` over `-sum` rows from several parts | one row per pair, counts summed (the documented PARTGOR recipe) | one row per part: LD_g00…g11 end up in the group key | `cmd.gtld.calc_sums_partition_counts_before_calculating` |
| `COLLECT -var` once the window is full | 1.25, 9.6875 | 0.0, 8.4375: the row that fills the window also removes a value that was never added | `cmd.collect.var_is_wrong_once_the_window_fills` |
| `COLLECT -std -var` | columns as headed | values swapped against the header | `cmd.collect.std_and_var_columns_are_swapped` |
| `REGRESSION` on character-coded values (the default) | intercept 1.0 | −71.0: each value is read as its character code ('0' = 48); logistic likewise | `cmd.regression.default_values_are_read_as_character_codes` |
| `REGRESSION -linear` p-values | t with n−k df: 0.10557 | normal: 0.0046777. The column is named `Z_stat`, so possibly deliberate, but anti-conservative at small n | `cmd.regression.covar_adds_a_coefficient_per_covariate` |

For GAVA: of the 70 labellings, 3 put 6 alleles in cases and 35 have pA ≤ pU;
3 + 35 = 38. For GTLD, D = −22/196 and the engine divides by max(p1q1,
(1−p1)(1−q1)) = 64/196 where Lewontin takes the min, 36/196.

### 2.19 Other wrong results

| Surface | What happens | Case |
|---|---|---|
| `VCFGTITEM` | Multi-allelic genotypes pick the wrong PL/GL item: `0/2` gives index 2 (c), VCF order says 3 (d) | `fn.vcfgtitem.triallelic_genotype_follows_vcf_order` |
| `CHARS2PRHOM`, `CHARS2PRHET` | Swapped: each reads the other's character, against the docs and `CHARS2DOSE`/`CHARS2GT` | `fn.chars2prhom.reads_the_hom_character`, `fn.chars2prhet.reads_the_het_character` |
| `MONTHDIFF`, `YEARDIFF` | Days ÷ 30 and ÷ 365: 1 Jan → 1 Mar 2017 is 1 month, 1 Jan 2000 → 31 Dec 2003 is 4 years | `fn.monthdiff.two_calendar_months_of_59_days`, `fn.yeardiff.three_years_spanning_a_leap_day` |
| `DAYDIFF` and the two above | Count days between local-time instants, so the answer depends on the machine's time zone: 1 Mar → 1 Apr 2017 is 31 in UTC and 30 in New York. The cases avoid DST changes and pass in UTC, New York, London and Sydney | — |
| `SELFJOIN -f` | Distance one short for positive differences (2 where `JOIN -snpsnp -f` gives 3) | `cmd.selfjoin.fuzz_window_is_inclusive_and_x_requires_equal_columns` |
| `SEQ -l` | At a chromosome start the flank is cut rather than padded: 6 bases, not the documented 2l+1 | `cmd.seq.flank_at_the_chromosome_start_is_cut_short` |
| `GTTRANSPOSE -sep` | A tag list not in bucket order gives empty values for the out-of-order tags; `-cols` likewise | `cmd.gttranspose.sep_drops_tags_listed_out_of_bucket_order` |
| `MD5` | Printed in base 26, not hex; for a digest with the top bit set the value printed is 2^128 − D, so it cannot be compared with any other MD5 tool | `fn.md5.digest_with_the_high_bit_set` |
| `LOG` | ln(x)/ln(10): `LOG(1000)` is 2.9999999999999996, so `where log(1000)=3` is false. Same on macOS ARM and Linux x86 (CI) | `fn.log.of_a_power_of_ten_is_not_exact` |
| `BASEPN` | Converts n−1: the documented example starting at 0 gives `AAAAA@B` | `fn.basepn.documented_example_starts_at_zero` |
| `GTSHARE` | Identical multi-allelic genotypes share one allele, not two: `A,C` against `A,C` gives 1, the same alleles reordered (`C,A`) give 2. `compareVCFgt` returns early for an exact match. Fixed by ENGKNOW-4392 (#188) | `fn.gtshare.identical_multi_allelic_genotypes_share_both_alleles` |
| `CATCH` | An integer value comes back as a double (`3.0`) | `fn.catch.returns_the_value_or_the_fallback` |
| `LEFTJOIN` with two join types | Header built for the first type, rows for the second, so rows are wider than the header (recorded by baselines `cmd.leftjoin.flag_varseg`/`flag_segvar`) | — |

### 2.20 Crashes and error handling

| Surface | What happens | Case |
|---|---|---|
| `SEGWHERE -sh` | NullPointerException when the first row meets the condition | `cmd.segwhere.sh_crashes_when_the_first_row_is_true` |
| `TRYSELECT` | Only missing columns: Scala's "head of empty list" instead of the documented "ignored" | `cmd.tryselect.only_missing_columns_fails_with_an_internal_error` |
| `TRYWHERE` | Documented to ignore any exception; ignores only errors compiling the condition, and fails on a row it cannot evaluate | `cmd.trywhere.error_while_evaluating_a_row_is_not_ignored` |
| `IOTEST` | NullPointerException at `IOTestAnalyser.java:89`, with and without `-p` | excluded, see 3 |
| `GTTRANSPOSE -cols` | Empty marker file: NoSuchElementException | — |
| `KING -maxvars` | Message garbled by a Scala interpolation slip: `variant at (chrA 0 .chrom,chrA 0 .pos)` | baseline `cmd.king.flag_maxvars` |

### 2.21 The engine and its documentation disagree about options

Neither side is obviously wrong; each case pins the engine.

- `SEGWHERE -minseg` is required, though documented "Default is unlimited".
- `KING`/`KING2 -s` has no default, though documented "Default to comma"; the
  dummy chromosome is `chrA`, documented `ChrA`.
- `QUEEN` outputs `avgSharing Share Count`, not the KING columns its page promises.
- `CSVCC -u NA` is documented and rejected; the page gives the default as both 4 and
  3 (the engine uses 3).
- `COLLECT` requires one of `-ave/-sum/-std/-var`, though the usage shows them as
  optional.
- `LISTSORTASC` is documented with a separator argument that is not registered.
- `SELWHERE` in NOR counts ChromNOR/PosNOR as columns 1 and 2, and drops them when
  they are not selected; every other NOR command keeps them.
- `REGSEL`: the documented double backslash matches nothing in the command, though
  it works in the `regsel()` function.
- `MULTIMAP` names its columns after the map file's header, not `mVal1, mVal2`.
- The `GOR` and `GORIF` input sources declare `-c`, `-g`, `-q` and `-w`, and then
  reject each with "Argument(s) -c not a part of this command" (baselines
  `is.gor.flag_c` and friends).
- `BAMFLAG` has no column for 0x800 (supplementary), which its table lists.
- `GTGEN` writes `Bucket`/`Values`, documented `bucket`/`values`.
- `SPAN` and `SEGSPAN` merge abutting segments (100–200 and 200–300), while `JOIN
  -segseg` treats touching segments as not overlapping. An open question.
- A quoted option value keeps its quotes in `VARGROUP -sep ';'` but not in
  `THROWIF -m`.
- `CONTAINSANY` is documented as interchangeable with `LISTHASANY`; it matches
  substrings and splits a single literal at its comma, so the two differ.

### 2.22 Documentation errors

The engine is defensible; the page is wrong. Each has a case pinning the engine.

- `EFORM` prints `3.14e+00`, documented `3.14e0`; `GFORM(…,2)` prints `3.1`,
  documented `3.14` (`%g` precision counts significant digits).
- `PRPRPR2CHARS`'s example row is copied from `PRPR2CHARS`.
- `CHI` is the likelihood-ratio G statistic, not Pearson's chi-squared.
- `BASE26` uses lower case; documented A–P.
- `GTSTAT`, `GTFA`, `GTMA` take the chromosome first (10 arguments, documented 9);
  `IUPACGTSTAT` takes 3 (functions.rst lists 2).
- `CSCONTAINSALL`/`CSCONTAINSANY` are case-sensitive; functions.rst says not.
- `ISINT`, `ISFLOAT`, `ISLONG` and `LISTHASANY` work only inside `IF`.
- Copy errors: `chisquare.rst` is the CEIL page; the ACOS example calls `asin`; the
  COS usage says `sin`; `ln.rst` says LOG; `max.rst` usage says MIN; `sqr.rst` says
  square root; the `yeardiff.rst` example calls `daydiff`; the `listadd.rst`
  separator example calls LISTREVERSE; the `listsortasc.rst` example drops a value;
  DUNQUOTE's prose says single quotes; SIN and TAN examples claim exactly 1.0;
  `BUCKETSPLIT.rst` gives the default prefix as `b/_` (the engine uses `b_`).
- Empty pages: `pval.rst`, `revcompl.rst`. No page at all: ERF, ERFC, GAMMA,
  GAMMAC, GFFTAG, ISLONG, FILEPATH, FILECONTENT, INVCHISQUARE, BETA, BETAC,
  BINOMIAL, BINOMIALC, CATCH, CHAR, CODONS2AMINOS, CODONS2SHORTAMINOS, LONG, ONCE,
  STR2LIST, VCFGTITEM, NEGBINOMIAL(C), COUNTROWS, FIRST, SELFJOIN, UPTO,
  VALIDATECOLUMNS, IHE. Cases for these cite the source file and are marked
  `review`: they show the engine is consistent with itself, not that it is right.

### 2.23 Joins that silently miss or mangle rows

Found by giving every JOIN, LEFTJOIN, VARJOIN, MAP, MULTIMAP and INSET flag a
hand-derived case. The first four rows drop matches with no error; the GOR and
VARJOIN rows were each confirmed against a control case that finds the match once
the cause is removed.

| Surface | What happens | Case |
|---|---|---|
| `JOIN -snpseg -rstop` | The right segments are sized from column 3, not the `-rstop` column, so a long segment is never searched: a SNP at 4000 inside 100–5000 is missed. With `-maxseg 5000` it is found | `cmd.join.rstop_long_segment_missed_when_sized_from_column_3` |
| `JOIN -segseg -lstop` | The right file is sized through the left's `-lstop` column; a text column there fails the query | `cmd.join.lstop_in_a_segseg_join_fails_sizing_the_right_file` |
| `JOIN -segvar` | An undocumented default `-maxseg` of 300 silently drops longer deletions | `cmd.join.segvar_misses_a_deletion_longer_than_300_by_default` |
| `VARJOIN` default span | 100 bases, documented as 1000: the same repeat deletion written 500 bases apart is not joined | `cmd.varjoin.default_span_is_100_not_the_documented_1000` |
| `VARJOIN -as 2` | An identical multi-allelic row is missed while the same alleles in the other order join | `cmd.varjoin.as_2_misses_an_identical_multi_allelic_row` |
| `JOIN -m` | Returns one of several equally close overlaps; documented "one or many" | `cmd.join.m_returns_only_one_of_tied_closest_overlaps` |
| `JOIN -s` | Ignored: the dictionary column is always `Source` | `cmd.join.s_adds_the_dictionary_source_column` |
| `LEFTJOIN -t -c` | An unmatched left row gets count 1 and the fill twice: one column more than the header | `cmd.leftjoin.t_c_counts_the_fill_row_of_an_unmatched_row` |
| `MAP -not` | Does not negate; the non-matching row comes out without its Label column | `cmd.map.not_does_not_negate_the_lookup` |
| `MULTIMAP -not`, `-b` | Ignored | `cmd.multimap.not_is_ignored`, `cmd.multimap.b_is_ignored` |
| `INSET -cartesian`, `SELFJOIN -h` | Rows and header differ in width | `cmd.inset.cartesian_emits_rows_wider_than_the_header`, `cmd.selfjoin.h_leaves_the_header_narrower_than_the_rows` |

Disagreements with the pages rather than defects: `JOIN -ir` emits each right
row once where JOIN.rst's "Equivalent Queries" imply once per left row (the option
table agrees with the engine); `VARJOIN -r` also drops the right Pos; VARJOIN's
`-span` is measured between reference segments; `JOIN -p` widens the range start
by maxseg; LEFTJOIN refuses `-i/-ic/-ir/-n` without saying so; `MAP -b` writes the
mapped value or 0, not 1/0; `INSET -e/-m/-n/-s` and `-stdin` do nothing. The JOIN
distance is signed (negative upstream) and the count column is `overlapCount`;
neither is documented.

### 2.24 Grouping that crosses chromosomes, and other aggregation defects

| Surface | What happens | Case |
|---|---|---|
| `GROUP`, `GRANNO`, `ATMAX`, `ATMIN` with `-ordered` and a numeric bin | A `-gc` value ending chr1 and starting chr2 is one group: GROUP returns chr1/b with count 2 and loses chr2/b. PIVOT `-ordered` is correct | `cmd.group.ordered_merges_a_group_across_chromosomes` and the same id under granno, atmax, atmin |
| `RANK -b` | NullPointerException whenever the rank-1 row is not last in its bin | `cmd.rank.b_with_rank_one_before_other_rows_crashes` |
| `HIDE -sort` | Re-appends the hidden column, so nothing is hidden | `cmd.hide.sort_brings_the_hidden_column_back` |
| `VARNORM -seg` | Reads bpStart as 1-based: the normalised Ref does not match the reference | `cmd.varnorm.seg_reads_the_start_as_one_based` |
| `CSVSEL -vcf` | A missing bucket writes the tag name instead of `./.`; with `-dose` the values run together with no tabs (6 fields under 10 columns); `-threshold` compares with `>` where CHARS2GT and CSVCC use `>=`, and writes GP `;`-separated | `cmd.csvsel.vcf_missing_bucket_writes_the_tag_name`, `cmd.csvsel.dose_values_run_together_in_one_field`, `cmd.csvsel.threshold_is_strict_unlike_chars2gt` |
| `GROUP -h`, `GRANNO -h` | Leave the input header over rows of another width | `cmd.group.h_keeps_the_input_header_over_group_rows`, `cmd.granno.h_keeps_the_input_header_over_annotated_rows` |
| `GROUP -len` | Cuts a list mid-element and past the maximum (15 characters for 12); GRANNO cuts whole elements | `cmd.group.len_truncates_a_long_list` |

Disagreements and inconsistencies: medians of an even count take the upper value
for `GROUP -ic` and `GRANNO`, but average for `GROUP -fc`; `-std` divides by n in
GROUP/GRANNO and by n−1 in `RANK -z`; `GRANNO -len` defaults to 10000, documented
200; `GRANNO -range` without `-gc` leaves the set empty; `RANK -c` with `-gc`
counts the group, not the bin; `CSVSEL -u` defaults to 3, documented 4, and its
output follows the selection file's order; `BUCKETSPLIT -cs` turns an empty line
into an empty bucket, documented as no result; `GRANNO.rst` documents a `-steps`
that is not registered.

### 2.25 Input sources

| Surface | What happens | Case |
|---|---|---|
| `GORIF a -dh cols b` with `a` missing | "-dh not a part of this command": the missing file is filtered out, then `-dh` is removed by its position in the unfiltered list | `is.gorif.dh_after_a_missing_file` |
| `GORIF` and empty files | Documented to skip them; checks only existence, so an empty file fails the query, and `-dh` over one fails with "Input source contains no header" | `is.gorif.skips_an_empty_file`, `is.gorif.dh_when_the_only_file_is_empty` |
| `NOR -s` on a dictionary | With `-f`, the name is passed as a second input file ("Input source does not exist: Who"); without `-f`, ignored | `is.nor.s_with_f_on_gord_names_source_column`, `is.nor.s_without_f_on_gord_is_dropped` |
| A row with a missing trailing column | A raw `StringIndexOutOfBoundsException` (`RowBase.testColumnIndex` tests `>` for `>=`); `-nv` protects CALC/WHERE but not SELECT | `is.nor.short_row_without_nv_fails`, `is.nor.nv_does_not_cover_select` |
| `NOR -m`, `-d` | `-m` hides the modification date, documented as showing it; a listing is one level unless `-r`, and `-d` is ignored without `-r` (documented default infinite) | `is.nor.m_omits_modification_date`, `is.nor.d_without_r_is_ignored` |
| `GORROWS` | Stops before the stop position, as its examples do; its prose says the last row has it, and `gor -p` includes both ends | `is.gorrows.p_stops_before_the_stop_position` |

`GOR -X` and `-dict` are accepted and never read; `-w` is in GOR.rst's usage line
and rejected (2.21).

### 2.26 Files of unusual shape

The suite now reads multi-block GORZ and BGZF files, a 70 000-character value, CRLF
endings, unterminated last lines and UTF-8 correctly, including seeks and joins
across block boundaries (`cases/spec/edge`, fixtures in `data/edge`). What it found:

- A VCF with exactly one sample renames that column to `VALUES`, so a query naming
  the sample fails (`edge.vcf_blocks.a_single_sample_column_is_renamed_values`).
- NOR does not recognise a header after a UTF-8 byte order mark: the header becomes
  a data row and the columns `col1, col2` (`edge.file_shapes.nor_ignores_a_utf8_byte_order_mark`).
- NOR keeps the quotes around a quoted CSV value (`"x,y"`).
- Empty files are refused everywhere, including an empty INSET set, which could
  reasonably mean "exclude nothing".
- A duplicate column name gets an `x` suffix, undocumented.
- GOR.rst says contigs are ordered lexicographically; basicGORqueries.rst says
  1–22, X, Y, M. The engine is lexicographic (chr10 before chr2). A file in
  karyotypic order silently loses chr10 under `-p` and JOIN — a documented hazard,
  but silent.

### 2.27 Scripts, macros and parallel queries

Found by writing cases for the branches the corpus never took (round 3). Each case
states the correct answer and pins what the engine does, `source: review`.

| Surface | What happens | Case |
|---|---|---|
| `DEF` before `)` | `def lim = 60; … where (Pos > lim)` fails with a regex error, "Unmatched closing ')'": the expansion builds a pattern from ` lim)` without escaping the parenthesis | `script.def.plain_name_before_a_closing_parenthesis` |
| `DEF` with parameters after `(` | `calc x (s4(1,2,3,4))*2` is never expanded, so CALC sees the bare name `s4`; after a comma it works | `script.def.four_parameter_macro_after_a_parenthesis_and_a_comma` |
| `PARALLEL -limit N` | Allows N−1 tasks: the check runs after the task is counted. The page gives the default as 1000; the code uses 10000 | `parallel.limit_allows_that_many_tasks` |
| `PGOR -split size:overlap` with `##WHERE_SPLIT_WINDOW##` | Rows in the overlap come back twice: the filter uses the overlapped bounds, contrary to parallelGOR.rst | `pgor.split_overlap_with_the_split_window_keeps_each_row_once` |
| `PARTGOR -gordfolder`, `PARALLEL -gordfolder` | Fail reading parts they never wrote (with `pgor` inside, PARTGOR works) | `partgor.gordfolder_gives_back_every_row`, `parallel.gordfolder_reads_back_the_parts` |
| A script with two final statements | The "only one final command" check tests the map's values, not its keys, so it never fires and the last statement silently wins | pinned `script.create.two_final_queries_last_one_wins` |
| `PARTGOR` | Prints debug lines (`splitSize …`) to standard output | — |

### 2.28 Expressions and list functions

| Surface | What happens | Case |
|---|---|---|
| `#3f` (column by number, read as float) | Fails "For input string: 1.5": registered as a long variable | pinned `calc.colref.type_suffixes_choose_the_reading` |
| `^` | `2^31` is 2147483647 (clamped to Int) and `2^-1` is 0 | pinned `calc.power.past_the_integer_range`, `calc.power.negative_integer_exponent_keeps_the_fraction` |
| `LIKE` | Regex metacharacters are not escaped: `'B.CA*'` matches `BRCA1` | pinned `calc.like.a_dot_in_the_pattern_is_literal` |
| `WHERE x ~ 'p'` | Case-insensitive, though filteringStreams.rst calls it LIKE; SELWHERE's `~` is case-sensitive | pinned `calc.like.tilde_is_the_same_as_like` |
| `SELWHERE` | `NOT` swallows the rest of the expression; `colnum/2` is integer division; `'CCC' = colname` is refused as incompatible types | pinned `cmd.selwhere.not_and_in`, `cmd.selwhere.integer_division_keeps_the_fraction`, `cmd.selwhere.concatenation_and_constant_on_the_left` |
| `LISTSIZE` etc. | A separator of two or more characters is read as a regular expression: `listsize('a..b..c','..')` is 4 | pinned `fn.listsize.separator_is_not_a_regular_expression` |
| `LISTNTH` | Exactly one past the end crashes with the message `null`; further past gives empty | pinned `fn.listnth.past_the_end_is_empty` |
| `LISTMAP` | The documented example `'x+1'` is refused: `x` is string-only | pinned `fn.listmap.documented_numeric_example_adds_one` |
| `RENAME` | With 7 groups it silently renames nothing (6 are supported) | pinned `cmd.rename.*` |

### 2.29 Storage formats that change data

| Surface | What happens | Case |
|---|---|---|
| `WRITE -c` (column-compressed GORZ) | Does not round-trip: `007` comes back as `7`, `+5` and `-0` lose their signs, and Long.MAX, 0, Long.MIN come back wrong (the value range overflows). Silent data change | `model.*` in `cases/spec/model/gorz_column_encoding.yml` |
| Parquet WHERE pushdown | Drops the last character of the compared value: `B > 15` keeps every row, `B = 20` and `B <= 20` keep none, `C > 2.5` keeps 2.5, and some comparisons fail "For input string" | `cases/spec/model/parquet.yml` |
| `.nord` | A column named `SourceType` suppresses the Source column (substring match); a nested `.nord` as the first entry fails "Headers do not match" | `cases/spec/dict/nord_entries.yml` |
| Tabix `.gor.gz` | `-p` on a chromosome the file does not hold fails "Wrong position received after seek" instead of returning no rows | `cases/spec/model/gor_gz_tabix.yml` |
| CRAM `-ref <folder>` | Without a `ref.dict` in the folder the engine fetches reference data from ebi.ac.uk over the network (EBIReferenceSource). The suite's case stays offline only because its folder has a matching `ref.dict`. For a clinical deployment, an unannounced outbound call is a design question | `cases/spec/format/cram_reference.yml` |
| File sources | Many reads are closed by the finalizer, not explicitly ("Datasource closed via finalize method"): file handles stay open until garbage collection | — |

### 2.30 Analysis edge cases

| Surface | What happens | Case |
|---|---|---|
| `SELFJOIN`, 20+ rows in one bin | Switches to another algorithm that, with no fuzz, drops the distance and Posx columns: rows two columns narrower than the header | `cmd.selfjoin.twenty_rows_in_one_bin_keep_distance_and_pos_columns` |
| `CSVCC -probunphased` without `-threshold` | A blank genotype is counted in the integer counter only, so it is missing from the output | `cmd.csvcc.probunphased_counts_blank_and_missing_bucket_as_unknown` |
| `VARMERGE` | A multi-allelic row that cannot be minimised as a whole is returned on the full merged reference (`10 CGTACG CTTACG,TGTACG` for `10 CG CT,TG`) | `cmd.varmerge.alleles_that_minimise_differently_stay_whole` |
| `ADJUST` | A p-value of 0 is replaced by 10×Double.MIN_VALUE, so `-bonf` prints `1.0000e-322` | `cmd.adjust.zero_p_value_stays_zero` |
| `SEGWHERE -sh` | Also crashes at the first row of a later chromosome (2.20) | `cmd.segwhere.sh_eh_at_chromosome_edges_use_the_row_position` |

---

## 3. Not reached, and why

Not defects. Recorded so nobody re-derives the reason.

| Surface | Reason |
|---|---|
| `PLINKREGRESSION` | Shells out to the external `plink2` binary |
| `CMD`, `SQL`, `GORSQL`, `NORSQL`, `EXEC` and the input sources of the same names | Shell out or need a live database |
| `WRITE`, `BINARYWRITE`, `TEE`, `TSVAPPEND` | Write outside the result stream; the output is not the row set |
| `RANGE` | Registered with no options, so refused in both GOR and NOR; no documentation page. Excluded |
| `PLINKADJUSTMENT` | Shells out to `plink2` for any input row. Excluded |
| `IOTEST` | Undocumented, reports bytes and elapsed time, and crashes (2.20). Excluded |
| `IHE` pNIHE | Only the Mendelian dIHE column is derived by hand (`cmd.ihe.*`); the pNIHE likelihood model is undocumented, so it is pinned, not checked |
| `GAVA` randomised branch | Uses an unseeded `new Random()`; only the exhaustive branch (C(n, controls) ≤ the iteration cap) is deterministic, and the cases are sized for it |
| `GTLD` double heterozygotes | Need the EM phasing, whose convergence is undocumented; fixtures avoid them |
| 12 input-source flags | Read as strings with no documented argument name — a value would be a guess. Listed in `inventory/gaps.txt` |
| `SIGNATURE -timeres`, `KING -sym` | Clock-derived and order-unstable respectively; excluded by name, their commands otherwise covered |
| 24 functions | Report the clock, machine, JVM or build identity; screened by `CaseLint` |

---

## 4. Notes on the suite itself

Limitations of the harness, worth knowing before trusting a number from it.

- **What the coverage numbers measure.** `:compat:branchWorklist` counts branches
  in code that defines query behaviour (`:gortools` and `:model`), leaving out
  generated code and the equality methods Scala generates for case classes, which
  are about 40% of the raw branches in that code (two thirds in the analyses) and
  unreachable from a query. On that measure
  the corpus takes 57.9% of 20 391 branches (46.5% before round 3). The raw JaCoCo
  totals for both modules (53.5% of lines, 32.6% of branches) include all of that.
- **Pinned cases are change detection, not correctness.** `cases/pinned` holds
  hand-written baseline-tier cases that reach a branch whose correct output could
  not be derived independently. Their output is recorded by `:compat:accept` like
  a generated baseline.
- **The fix branches were used as real mutants.** Merging each of the five fix
  branches into this one turned at least one case red for every defect they fix,
  and found a regression in one of them (COLUMNSORT -s dropping a column, fixed
  on its branch). Three of the other behaviour changes they describe turned
  nothing red: GTSHARE on identical input
  (now pinned), the date functions' time-zone independence and NORIF's -dh fix
  (neither observable from a case).
- **Mutation testing works per case but costs a full coverage pass.** PIT treats
  each parameterised case as its own test, so a mutant runs only the cases that
  reach it; the first pass over the whole suite takes about 8 minutes. On RowNum
  and Skip it killed 14 mutants and 6 survived, two of them real gaps. Cases that
  go through the parallel executor (CREATE, PGOR, PARTGOR, PARALLEL) fail under
  PIT's instrumentation and are skipped there. It runs weekly, not per pull
  request (`compat-nightly.yml`).

- **Some functions differ by platform in the last bit.** `java.lang.Math` lets
  `sin`, `cos` and the like be one ulp off, and the result differs between macOS on
  ARM and Linux on x86: `fn.sin.call`, recorded on a Mac, failed in CI. The
  trigonometric functions are therefore recorded through `FORM(…,1,12)`, in the
  generator and in the spec cases. Other `Math`-based results matched across both
  platforms so far; a new mismatch of that kind belongs on the same list rather
  than being re-accepted.

- **The stability probe is probabilistic.** It runs a case three times, varying the
  project root's path length. That reliably catches output containing a path, but a
  case whose *row order* varies is caught only sometimes — `KING -sym` was caught,
  released, and had to be named explicitly. A known-unstable case belongs in
  `exclusions.yml`, not in the probe.
- **The static screen and the probe cover different blind spots**, and both are
  needed. The probe found `CPULOAD`, `FREEMEM`, `THREADID`; it could not find
  `MAXMEM`, `GORVERSION`, `IP` or `ARCH`, which are stable within a run and change
  between machines or commits. Four separate additions to the list came from
  baselines moving for no reason — the last, `MAJORVERSION`/`MINORVERSION`, from
  rebasing onto an upstream VERSION bump, which is exactly the event they track and
  exactly what makes them useless as behaviour.
- **Coverage is a poor measure of this suite.** It reaches 25.7% of `:gortools`
  instructions alone, but only **+3.3pp of branch coverage on top of the unit
  tests** — most of what it executes, they already cover. Its value is the
  committed outputs (905 when this was measured) that fail when behaviour moves, which no ratio can see. Use
  `:compat:marginalCoverageReport`, not `:compat:coverageReport`, when quoting a
  number. Note also that 28% of `:gortools` is one generated class,
  `gorsat/parser/FunctionSignature`, whose 3,907 `getSignature` overloads are
  reachable only by direct invocation and never by running a query — excluding it,
  the figures are 35.4% for this suite against 51.0% for the unit tests.
- **Gaps are split into excluded and reachable** in the report because most of what
  remains is deliberate; one combined number read as dozens of open leads when
  there were nine. Both reached zero for commands and for flags, so every pipe
  command and every flag on one was covered or excluded with a reason. Merging
  main's LIFTOVER rework reopened 18 reachable flag gaps; `:compat:report` has
  the current figure. The
  report names the reachable flag gaps outright while there are few of them, since
  a count alone gave no way to find out which they were.
- **A repeated top-level key in a curated YAML file silently discards the earlier
  one.** This cost 13 cases before `CuratedYaml.requireUniqueTopLevelKeys` was
  added, and it had already happened twice.
- **The flag matrix tests one flag at a time**, so a flag that only means something
  beside another flag generates a case that records nothing: `CSVSEL -hide` is
  rejected without `-tag`, and `DAGMAP -ps` names the separator of a column only
  `-dp` turns on, so its generated output is byte-identical to the bare case. Those
  pairings are asserted as spec cases instead. The generated cases are kept, since
  what they record — the rejection, and the absence of an effect — is also real.
- **A command's required flags are curation, not discovery.** `INSET` and `DAGMAP`
  both reject a query with no `-c` before looking at anything else, so until
  `command-args.yml` named it, 16 of their generated baselines recorded one parse
  error and nothing about GOR. A baseline whose content is `ERROR: Value option -c
  is not found` is worth reading as a gap, not as coverage.
- **The duplicate-key rule applies one level down too.** Merging the two `PRGTGEN`
  sections left six flags listed twice inside the one block, where YAML again keeps
  the last and drops the first silently — SnakeYAML only warns. `CuratedYaml` now
  checks nested keys as well as top-level ones.
