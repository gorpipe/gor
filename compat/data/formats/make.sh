#!/usr/bin/env bash
# Rebuilds the binary format fixtures in this directory from the text sources
# beside them. Everything here is synthetic: hand-written reads and variants
# against the made-up reference in ref.fa. No sample data.
#
# Needs samtools, bgzip and tabix on PATH, and a built gorpipe
# (./gradlew installDist) for the .gorz file.
#
# The reference matches Fixtures.SEQUENCES: chr1 is ACGT repeated, chr2 is TTGCA
# repeated, so a read's bases and the expected MD tags can be checked by hand.
set -euo pipefail
cd "$(dirname "$0")"
REPO=$(cd ../../.. && pwd)
GORPIPE=$REPO/gorscripts/build/install/gorscripts/bin/gorpipe

{
  echo ">chr1"; python3 -c "print('ACGT'*250)"
  echo ">chr2"; python3 -c "print('TTGCA'*200)"
} > ref.fa
samtools faidx ref.fa

samtools view -b -o reads.bam reads.sam
samtools index reads.bam
samtools view -C -T ref.fa -o reads.cram reads.sam
samtools index reads.cram

bgzip -c vars.vcf > vars.vcf.gz
tabix -f -p vcf vars.vcf.gz

rm -f vars.gorz
"$GORPIPE" "gor $PWD/vars.gor | write $PWD/vars.gorz" -gorroot "$PWD" > /dev/null
rm -rf vars.gorz.meta
