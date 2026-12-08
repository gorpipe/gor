package org.gorpipe.gornew.arrow;

import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.BitVector;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.Float8Vector;
import org.apache.arrow.vector.IntVector;
import org.apache.arrow.vector.VarCharVector;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.Schema;

import java.util.Arrays;
import java.util.List;

/**
 * A batch's rows as the lines a reader handed over, and the Arrow vectors laid out from them.
 *
 * Laying every column of every row out as an Arrow vector when the batch is built was most of
 * what reading a text file cost under Arrow — for columns a query never reads, and for rows a
 * filter drops straight after. So the lines are kept, a cell is read where it lies, and a column
 * becomes an Arrow vector only when something asks for it as one: a kernel, or a writer of Arrow
 * files. A filter on one column of forty lays out that one.
 *
 * The vectors belong to the batch the lines came in, and are freed with it. A column may be laid
 * out from a view of the batch — a filter's selection, an operator's derived batch — on any
 * thread, so laying out is synchronized.
 */
final class LineLayout {

    private final Schema schema;
    private final BufferAllocator allocator;
    /** Row {@code r} runs from {@code rowStart[r]}; its cell {@code c} ends at {@code cellEnd[c][r]}. */
    final byte[] block;
    final int[] rowStart;
    final int[][] cellEnd;
    private final int rows;
    private final FieldVector[] laid;
    private final ColumnVector[] views;
    private boolean closed;

    LineLayout(Schema schema, BufferAllocator allocator, byte[] block, int[] rowStart,
               int[][] cellEnd, int rows) {
        this.schema = schema;
        this.allocator = allocator;
        this.block = block;
        this.rowStart = rowStart;
        this.cellEnd = cellEnd;
        this.rows = rows;
        this.laid = new FieldVector[schema.size()];
        this.views = new ColumnVector[schema.size()];
    }

    /**
     * Column {@code c} as an Arrow column, laid out on the first call. Text, as it was read,
     * whatever the declared type; a column empty on every row is a vector of its declared type
     * with every value null, as it is when written a cell at a time.
     */
    synchronized ColumnVector arrow(int c) {
        if (closed) throw new IllegalStateException("The batch has been closed");
        ColumnVector view = views[c];
        if (view != null) return view;
        DataType declared = schema.field(c).type();
        String name = schema.field(c).name();
        FieldVector v = column(allocator, name, block, rowStart, cellEnd, c, rows, rows);
        if (v == null) {
            v = allNull(declared, name);
            view = ArrowColumns.of(declared, v);
        } else {
            v.setValueCount(rows);
            view = declared == DataType.STRING ? ArrowColumns.of(DataType.STRING, v)
                    : ArrowColumns.text(declared, (VarCharVector) v);
        }
        laid[c] = v;
        views[c] = view;
        return view;
    }

    /** Every column laid out, in column order. */
    synchronized List<FieldVector> all() {
        for (int c = 0; c < laid.length; c++) arrow(c);
        return List.of(laid);
    }

    synchronized void close() {
        if (closed) return;
        closed = true;
        for (FieldVector v : laid) if (v != null) v.close();
        Arrays.fill(laid, null);
        Arrays.fill(views, null);
    }

    private FieldVector allNull(DataType type, String name) {
        FieldVector v = switch (type) {
            case STRING -> new VarCharVector(name, allocator);
            case INT -> new IntVector(name, allocator);
            case LONG -> new BigIntVector(name, allocator);
            case DOUBLE -> new Float8Vector(name, allocator);
            case BOOLEAN -> new BitVector(name, allocator);
        };
        try {
            v.setInitialCapacity(Math.max(1, rows));
            v.allocateNew();
            v.setValueCount(rows);
        } catch (RuntimeException e) {
            v.close();
            throw e;
        }
        return v;
    }

    /**
     * Lays column {@code c} of rows {@code [0, rows)} out as a VarChar vector with room for
     * {@code valueCapacity} values: the column's cells, offsets and null bits. An empty cell is
     * null. Null when every cell is empty, leaving the caller to decide what such a column is.
     * The vector's value count is left for the caller to set.
     *
     * A first pass over the cell ends sizes the column; the second writes each cell, its offset and
     * its null bit where they go, a cell eight bytes at a time. With Arrow's bounds checks on, the
     * column is gathered on the heap and copied in instead.
     */
    static VarCharVector column(BufferAllocator allocator, String name, byte[] block, int[] rowStart,
                                int[][] cellEnd, int c, int rows, int valueCapacity) {
        int[] starts = c == 0 ? rowStart : cellEnd[c - 1];
        int startAdd = c == 0 ? 0 : 1;
        int[] ends = cellEnd[c];
        long total = 0;
        int present = 0;
        for (int r = 0; r < rows; r++) {
            int len = ends[r] - (starts[r] + startAdd);
            total += len;
            if (len > 0) present++;
        }
        if (present == 0) return null;
        VarCharVector v = new VarCharVector(name, allocator);
        try {
            // Eight bytes over, for the last cell's word copy to run into.
            v.allocateNew(total + WORD_BYTES, Math.max(1, Math.max(valueCapacity, rows)));
            if (ArrowColumns.Raw.UNCHECKED) {
                layOutUnchecked(v, block, starts, startAdd, ends, rows);
            } else {
                layOutChecked(v, block, starts, startAdd, ends, rows, (int) total);
            }
            v.setLastSet(rows - 1);
        } catch (RuntimeException e) {
            v.close();
            throw e;
        }
        return v;
    }

    private static void layOutUnchecked(VarCharVector v, byte[] block, int[] starts, int startAdd,
                                        int[] ends, int rows) {
        long data = v.getDataBuffer().memoryAddress();
        long offsets = v.getOffsetBuffer().memoryAddress();
        long validity = v.getValidityBuffer().memoryAddress();
        int at = 0;
        int bits = 0;
        for (int r = 0; r < rows; r++) {
            int start = starts[r] + startAdd;
            int len = ends[r] - start;
            if (len > 0) {
                copyCell(block, start, len, data + at);
                at += len;
                bits |= 1 << (r & 7);
            }
            org.apache.arrow.memory.util.MemoryUtil.putInt(offsets + 4L * (r + 1), at);
            if ((r & 7) == 7) {
                org.apache.arrow.memory.util.MemoryUtil.putByte(validity + (r >>> 3), (byte) bits);
                bits = 0;
            }
        }
        if ((rows & 7) != 0) {
            org.apache.arrow.memory.util.MemoryUtil.putByte(validity + (rows >>> 3), (byte) bits);
        }
    }

    private static void layOutChecked(VarCharVector v, byte[] block, int[] starts, int startAdd,
                                      int[] ends, int rows, int total) {
        byte[] data = new byte[total];
        int[] offsets = new int[rows + 1];
        int bitBytes = (rows + 7) >>> 3;
        byte[] bits = new byte[bitBytes];
        int at = 0;
        for (int r = 0; r < rows; r++) {
            int start = starts[r] + startAdd;
            int len = ends[r] - start;
            if (len > 0) {
                System.arraycopy(block, start, data, at, len);
                at += len;
                bits[r >>> 3] |= (byte) (1 << (r & 7));
            }
            offsets[r + 1] = at;
        }
        java.lang.foreign.MemorySegment.copy(data, 0, ArrowColumns.Raw.view(v.getDataBuffer()),
                java.lang.foreign.ValueLayout.JAVA_BYTE, 0, at);
        java.lang.foreign.MemorySegment.copy(offsets, 0, ArrowColumns.Raw.view(v.getOffsetBuffer()),
                OFFSET, 0, rows + 1);
        java.lang.foreign.MemorySegment.copy(bits, 0, ArrowColumns.Raw.view(v.getValidityBuffer()),
                java.lang.foreign.ValueLayout.JAVA_BYTE, 0, bitBytes);
    }

    /**
     * Copies {@code src[from, from + len)} to an address eight bytes at a time. The last word
     * may run past the cell: into where the next cell goes, which overwrites it, or into the
     * eight bytes kept spare past the column's end. Only reading past the end of {@code src}
     * is avoided, a byte at a time.
     */
    static void copyCell(byte[] src, int from, int len, long dst) {
        int k = 0;
        for (; k + WORD_BYTES <= len; k += WORD_BYTES) {
            org.apache.arrow.memory.util.MemoryUtil.putLong(dst + k, (long) WORD.get(src, from + k));
        }
        if (k == len) return;
        if (from + k + WORD_BYTES <= src.length) {
            org.apache.arrow.memory.util.MemoryUtil.putLong(dst + k, (long) WORD.get(src, from + k));
            return;
        }
        for (; k < len; k++) org.apache.arrow.memory.util.MemoryUtil.putByte(dst + k, src[from + k]);
    }

    private static final int WORD_BYTES = 8;

    private static final java.lang.invoke.VarHandle WORD = java.lang.invoke.MethodHandles
            .byteArrayViewVarHandle(long[].class, java.nio.ByteOrder.nativeOrder());

    private static final java.lang.foreign.ValueLayout.OfInt OFFSET =
            java.lang.foreign.ValueLayout.JAVA_INT_UNALIGNED.withOrder(java.nio.ByteOrder.LITTLE_ENDIAN);
}
