package org.gorpipe.gornew.sources;

import java.util.List;

public final class StandardChromosomes {
    private StandardChromosomes() {}

    /**
     * The human build's chromosomes, in the order a GOR file and PGOR's output hold them: the text
     * order of their names, as old gorpipe sorts them (chr1, chr10, ..., chr19, chr2, chr20, ...).
     * PGOR joins its partitions' output in this order, so a numeric order put chr10 after chr9 and
     * the result out of order for anything reading it after.
     */
    public static final List<String> HUMAN = List.of(
            "chr1", "chr10", "chr11", "chr12", "chr13", "chr14", "chr15", "chr16", "chr17", "chr18",
            "chr19", "chr2", "chr20", "chr21", "chr22", "chr3", "chr4", "chr5", "chr6", "chr7",
            "chr8", "chr9", "chrM", "chrX", "chrY");
}
