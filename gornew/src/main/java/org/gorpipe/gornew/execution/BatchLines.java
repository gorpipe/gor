package org.gorpipe.gornew.execution;

import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.Digits;
import org.gorpipe.gornew.api.Utf8Bytes;
import org.gorpipe.gornew.api.kernels.RenderKernel;

/**
 * A batch's rows as tab-separated lines, laid out a column at a time.
 *
 * Going row by row, every cell asks its own column for its nullness, length and bytes — calls on
 * a different column each time, which the JIT cannot specialise, and for an Arrow column an
 * off-heap copy per cell. Here each row gets a slot as long as its cells can be, the columns are
 * written into those slots one after another, and the rows are then closed up, each ending in a
 * newline, one after the other in {@link #bytes}. A column of Arrow text is copied out of its
 * buffer once.
 *
 * The slot needs each cell's length, or a bound on it, before anything is written: exact for a
 * column holding its text, fixed by type for a number or boolean. A column whose cells could be
 * any length until rendered — Strings held as Java Strings — cannot be laid out this way, and
 * {@link #lay} declines, having laid out nothing.
 */
public final class BatchLines {

    private final RenderKernel render;
    private byte[] buf = new byte[8192];
    /** Where each row starts in {@link #buf}, and while laying out, where its next byte goes. */
    private int[] start = new int[1024];
    private int[] pos = new int[1024];
    private int rows;
    private int length;
    /** Landing space for a column's values on their way out of Arrow; see ArrowColumns. */
    private final byte[][] cellScratch = {new byte[1 << 16]};
    private final StringBuilder scratch = new StringBuilder();

    public BatchLines(RenderKernel render) {
        this.render = render;
    }

    /**
     * Lays out rows {@code 0..n) of {@code columns} as lines, each after {@code prefix} when one
     * is given. A null column is an empty cell in every row.
     *
     * @return whether the rows were laid out; false, having laid out nothing, when a column's
     *         cells have no length bound
     */
    public boolean lay(ColumnVector[] columns, int n, byte[] prefix) {
        int cols = columns.length;
        if (cols == 0 || n == 0) return false;
        boolean[] text = new boolean[cols];
        int[] bound = new int[cols];
        for (int c = 0; c < cols; c++) {
            ColumnVector v = columns[c];
            if (v == null) continue;
            text[c] = v.holdsText();
            if (!text[c]) {
                bound[c] = boundOf(v.type());
                if (bound[c] < 0) return false;
            }
        }
        if (start.length < n) {
            start = new int[Integer.highestOneBit(n) * 2];
            pos = new int[start.length];
        }
        int prefixLength = prefix == null ? 0 : prefix.length;
        // Every row carries a tab between cells and a newline after the last.
        java.util.Arrays.fill(pos, 0, n, cols + prefixLength);
        for (int c = 0; c < cols; c++) {
            ColumnVector v = columns[c];
            if (v == null) continue;
            if (text[c]) {
                if (org.gorpipe.gornew.arrow.ArrowColumns.addTextLengths(v, n, pos)) continue;
                for (int r = 0; r < n; r++) {
                    if (!v.isNull(r)) pos[r] += v.byteLength(r);
                }
            } else {
                int b = bound[c];
                for (int r = 0; r < n; r++) pos[r] += b;
            }
        }
        long total = 0;
        for (int r = 0; r < n; r++) {
            start[r] = (int) total;
            total += pos[r];
        }
        if (total > Integer.MAX_VALUE - 8) return false;
        ensure((int) total);
        byte[] out = buf;
        System.arraycopy(start, 0, pos, 0, n);
        if (prefixLength > 0) {
            for (int r = 0; r < n; r++) {
                System.arraycopy(prefix, 0, out, pos[r], prefixLength);
                pos[r] += prefixLength;
            }
        }
        for (int c = 0; c < cols; c++) {
            ColumnVector v = columns[c];
            if (v != null && (!text[c] || !org.gorpipe.gornew.arrow.ArrowColumns.writeTextCells(v, n,
                    out, pos, cellScratch))) {
                if (text[c]) {
                    for (int r = 0; r < n; r++) {
                        if (!v.isNull(r)) pos[r] += v.copyBytes(r, out, pos[r]);
                    }
                } else {
                    for (int r = 0; r < n; r++) {
                        if (!v.isNull(r)) pos[r] += renderNumber(v, r, out, pos[r]);
                    }
                }
            }
            byte sep = c == cols - 1 ? (byte) '\n' : (byte) '\t';
            for (int r = 0; r < n; r++) out[pos[r]++] = sep;
        }
        // Close up the gaps a bound left.
        int w = start[0];
        for (int r = 0; r < n; r++) {
            int len = pos[r] - start[r];
            if (w != start[r]) System.arraycopy(out, start[r], out, w, len);
            start[r] = w;
            w += len;
        }
        rows = n;
        length = w;
        return true;
    }

    /** The lines laid out, one after another, each ending in a newline. */
    public byte[] bytes() {
        return buf;
    }

    /** How many bytes the lines take, newlines included. */
    public int length() {
        return length;
    }

    /** Where row {@code r}'s line starts in {@link #bytes}. */
    public int rowStart(int r) {
        return start[r];
    }

    /** Where row {@code r}'s line ends in {@link #bytes}, before its newline. */
    public int rowEnd(int r) {
        return (r + 1 < rows ? start[r + 1] : length) - 1;
    }

    /** The most bytes a value of a type that is not text can take written out; -1 for no bound. */
    private static int boundOf(DataType type) {
        return switch (type) {
            case INT, LONG -> 20;
            case DOUBLE -> Digits.MAX_DOUBLE_BYTES;
            case BOOLEAN -> 5;
            default -> -1;
        };
    }

    /** A number or boolean through the kernel, or as characters when the kernel declines it. */
    private int renderNumber(ColumnVector v, int r, byte[] dst, int at) {
        int written = render.render(v, r, dst, at);
        if (written != RenderKernel.DECLINED) return written;
        scratch.setLength(0);
        v.appendTo(scratch, r);
        return Utf8Bytes.encode(scratch, 0, scratch.length(), dst, at);
    }

    private void ensure(int needed) {
        if (needed <= buf.length) return;
        int grown = buf.length;
        while (grown < needed) grown <<= 1;
        buf = java.util.Arrays.copyOf(buf, grown);
    }
}
