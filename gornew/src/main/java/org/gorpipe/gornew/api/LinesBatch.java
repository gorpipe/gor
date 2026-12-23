package org.gorpipe.gornew.api;

/**
 * A batch that may keep its rows as the lines they were read as: every column in place, cells
 * tab-separated, an empty cell empty. An operator that moves or writes such rows can move their
 * bytes rather than their cells.
 *
 * The heap model's batches read from text keep their lines, and so do the Arrow model's, which
 * lay a column out as an Arrow vector only when something reads it as one.
 */
public interface LinesBatch extends RecordBatch {

    /** Whether the batch keeps its rows as lines; the methods below are only for one that does. */
    boolean hasLines();

    /** The block the rows live in. */
    byte[] lines();

    /** Where row {@code r} begins in {@link #lines}. */
    int rowStart(int r);

    /** Where row {@code r} ends in {@link #lines}, its last cell's end. */
    int rowEnd(int r);

    /** Where cell {@code c} of row {@code r} ends; the next begins one tab later. */
    int cellEnd(int c, int r);
}
