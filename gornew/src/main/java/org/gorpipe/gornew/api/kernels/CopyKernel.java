package org.gorpipe.gornew.api.kernels;

import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.RowModel;

/**
 * Moving a value from a column into a builder without taking it apart on the way.
 *
 * An operator that copies rows — merge, join, sort — went through the accessor matching the
 * column's declared type, so a numeric column that was still holding the text it was read as got
 * parsed on the way out and rendered again on the way in. That costs twice over and loses the
 * value's own spelling: "0.3010" came back as "0.301" and "007" as "7", where a scan of the same
 * file returns them untouched and so does the old engine.
 *
 * A model that stores its values as bytes can hand them straight across instead, which is both
 * faster and faithful. Declining leaves the caller on the typed path.
 */
public interface CopyKernel {

    /**
     * Copies one cell into {@code dst}, returning false if this kernel cannot.
     *
     * A false answer must leave the builder untouched, since the caller will then write the cell
     * itself.
     */
    boolean copyCell(ColumnVector src, int srcRow, RowModel.BatchBuilder dst, int dstCol, int dstRow);
}
