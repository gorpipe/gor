package org.gorpipe.gornew.logical;

import org.gorpipe.gornew.api.Schema;

import java.util.List;

/**
 * SORT. Old gorpipe spells this {@code sort <binSize|CHROM|GENOME> [-c cols]}: it sorts within a
 * window of {@code window} base pairs and errors when the input is misordered by more than that.
 * GENOME is the whole-genome case and is served by an external merge sort with spill.
 *
 * A bare {@code sort} with no bin size is a gornew extension, equivalent to GENOME.
 *
 * @param window window size in base pairs; ignored when {@code mode} is GENOME
 * @param cols   tie-breakers applied only when chrom and pos are equal; empty means fall back to
 *               the remaining columns as text, matching old gorpipe
 */
public record Sort(LogicalPlan input, BinMode mode, int window, List<SortCol> cols) implements LogicalPlan {

    /** Whole-genome sort with default tie-breaking. */
    public Sort(LogicalPlan input) {
        this(input, BinMode.GENOME, 0, List.of());
    }

    public Sort {
        cols = List.copyOf(cols);
    }

    @Override
    public Schema schema() {
        // Sort preserves schema and declares the output is genomic-ordered.
        Schema in = input.schema();
        return new Schema(in.fields(), true);
    }

    @Override
    public List<LogicalPlan> children() {
        return List.of(input);
    }

    @Override
    public String toString() {
        String bin = switch (mode) {
            case GENOME -> "genome";
            case CHROM -> "chrom";
            case NUMERIC -> String.valueOf(window);
        };
        return "Sort(" + bin + (cols.isEmpty() ? "" : ", -c " + cols) + ")";
    }
}
