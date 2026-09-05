package org.gorpipe.gornew.api;

/**
 * DataSources that can natively restrict reads to a (chrom, start, stop) range.
 * Implementations should seek the underlying iterator to (chrom, start) and only
 * yield rows up to (and including) stop. Returning false signals that the source
 * could not honor the range; callers must apply a row-level filter as fallback.
 */
public interface SupportsRangePushdown {
    boolean pushRange(String chrom, int start, int stop);
}
