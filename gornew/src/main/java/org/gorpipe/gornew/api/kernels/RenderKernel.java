package org.gorpipe.gornew.api.kernels;

import org.gorpipe.gornew.api.ColumnVector;

/**
 * Writes a value as the bytes an output stream wants, so a column already holding UTF-8 is copied
 * rather than converted.
 *
 * Most queries end in text. The output path built each row's characters and handed them to a
 * stream, which encoded them back to bytes — and the values it was widening into characters were,
 * for a text column or a numeric column that kept the text it was read as, already the bytes being
 * asked for. That is two passes and a widening for nothing.
 *
 * A kernel that cannot render a value returns -1 and the caller falls back to building the
 * characters, which is still correct and is what a double has to do anyway.
 */
public interface RenderKernel {

    /** Returned when the kernel will not render this value. */
    int DECLINED = -1;

    /**
     * Writes {@code row}'s value into {@code dst} at {@code at}.
     *
     * @return the number of bytes written, or {@link #DECLINED}. The caller guarantees at least
     *         {@link #upperBound} bytes of room.
     */
    int render(ColumnVector column, int row, byte[] dst, int at);

    /** An upper bound on the bytes {@link #render} needs for one value of this column. */
    int upperBound(ColumnVector column, int row);
}
