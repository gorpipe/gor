#!/usr/bin/env bash
# Rebuilds the fixtures in this directory (cases under cases/spec/model and cases/pinned/model).
# Everything is synthetic and written out below, so each expectation can be derived by hand. No sample data.
#
# Needs bgzip and tabix on PATH.
#
# tabix.gor.gz (+ .tbi)
#              a bgzipped, tabix-indexed .gor file. Header line Chrom Pos Id, then, in GOR's
#              lexicographic chromosome order: chr1 100 a1, chr1 200 a2, chr10 50 b1,
#              chr2 150 c1, chr2 250 c2, chrX 10 x1. Indexed with sequence column 1,
#              position column 2 and the header line skipped.
set -euo pipefail
cd "$(dirname "$0")"
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT

printf 'Chrom\tPos\tId\nchr1\t100\ta1\nchr1\t200\ta2\nchr10\t50\tb1\nchr2\t150\tc1\nchr2\t250\tc2\nchrX\t10\tx1\n' > "$TMP/tabix.gor"
bgzip -c "$TMP/tabix.gor" > tabix.gor.gz
tabix -f -s 1 -b 2 -e 2 -S 1 tabix.gor.gz
