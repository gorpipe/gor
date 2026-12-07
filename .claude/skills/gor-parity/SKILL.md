---
name: gor-parity
description: Run a GOR query through both the old gorpipe and the new gornew engines and byte-diff their outputs to verify parity
triggers:
  - gor-parity
  - gornew parity
  - gorpipe vs gornew
  - engine parity
---

# GOR engine parity check

Use this skill when the user wants to verify that the new `gornew` engine produces output identical to the old `gorpipe` engine for a given query. Invoked as `/gor-parity <query>` or by asking for a parity check.

## What it does

1. Build both engines if binaries are missing.
2. Run the query through old `gorpipe`.
3. Run the same query through new `gornew`.
4. Byte-for-byte compare the outputs with `diff`.
5. Report PASS (identical) or FAIL (print the diff).

## Commands

Build both engines if missing:

```bash
cd "$(git rev-parse --show-toplevel)"
./gradlew installDist :gornew:installDist
```

Run the query through old gorpipe:

```bash
./gorscripts/build/install/gorscripts/bin/gorpipe "<QUERY>" > /tmp/gor-parity-old.tsv
```

Run the query through new gornew:

```bash
./gornew/build/install/gornew/bin/gornew --project . "<QUERY>" > /tmp/gor-parity-new.tsv
```

Diff:

```bash
diff -u /tmp/gor-parity-old.tsv /tmp/gor-parity-new.tsv
```

## Interpretation

- Empty diff → **PASS** (byte-for-byte identical).
- Any diff → **FAIL**. Print the unified diff to the user, call out the first diverging line, and suggest likely culprits: parser, optimizer, expression evaluator, or TSV formatter. Do not auto-fix; leave the decision to the user.

## Supported gornew features (slices 1-8)

- Pipe commands: `gor`, `pgor`, `partgor` (PGOR partitions per chromosome; PARTGOR is an identity stub).
- Operators: `top`, `where`, `select`, `calc`, `group <bin>`, `merge`, `sort`, `write`.
- Expressions: `=`, `!=`, `<`, `<=`, `>`, `>=`, `and`, `or`, `+`, `-`, `*`, `/`, `%`. Functions: `upper`, `lower`, `len`, `substr`. Strict typing.
- Scripts: `create <name> = <q>; ...; gor [name]` and inline `<(...)>` subqueries.
- Sources: local `.gor` / `.gorz` / `.tsv` (native readers when format permits); HTTP/HTTPS, S3, GCS, Azure Blob, OCI, JDBC SQL/DB, named pipes — all supported via the existing `SourceProvider` SPI by URL scheme (`http://`, `s3://`, `gs://`, `az://`, `sql://`, `db://`).

## Known divergences (by design)

- `%` modulo: gornew accepts it; old gorpipe uses `mod(a,b)` instead.
- `select` without Chrom/Pos: gornew permits; old gorpipe rejects with "Position is invalid" since ordering is an optional capability in gornew.
- `pgor` per-partition stateful ops: gornew applies stateful ops globally over the merged stream; old gorpipe applies them per chromosome. Parity holds for stateless filters/projections/calcs after `pgor`; differs for `pgor x | top N`.
- `sort`: gornew is a global external sort; old gorpipe's `sort <bin>` is a window-local sort. Different operations.
- `merge`: rows at the same position go left input first; old gorpipe orders them by the rest of the row's text. Use `merge -c <every column after Pos>` (same columns both sides) for old gorpipe's order.
- `.gorz`: gornew can write/read true BGZF .gorz; old gorpipe uses its proprietary GORZ format. The CLI auto-detects BGZF magic and routes accordingly.

## Notes

- Both engines read the same file formats through the shared `SourceProvider` SPI for non-native formats (BAM, CRAM, Parquet, VCF, S3, etc.), so data drivers are not a source of divergence.
- For URL-based sources (HTTP/S3/etc.) the parity diff requires the URL to be reachable from both engines; credentials/network are environmental.
