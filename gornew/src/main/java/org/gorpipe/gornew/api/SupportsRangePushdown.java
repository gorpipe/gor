package org.gorpipe.gornew.api;

/**
 * DataSources that can natively restrict reads to a (chrom, start, stop) range — by seeking,
 * by skipping compressed blocks, or by skipping record batches, whichever the format allows.
 *
 * A range produces a <em>view</em> rather than changing the source it came from. A source is
 * shared: the same file opened twice in one script is one object, and a script that looks up two
 * ranges in it asks for two views. A seam that set the range on the source instead would have the
 * second lookup silently narrow the first.
 *
 * The range is a hint, not a contract — a view may still yield rows outside it, and callers
 * filter rows regardless. What it must not do is drop a row inside it.
 */
public interface SupportsRangePushdown {

    /**
     * A view of this source restricted to the range, or null if it cannot honor one — the caller
     * then reads everything and filters.
     */
    DataSource withRange(String chrom, int start, int stop);
}
