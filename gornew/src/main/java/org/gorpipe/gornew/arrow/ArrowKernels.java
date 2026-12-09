package org.gorpipe.gornew.arrow;

import org.apache.arrow.memory.util.ArrowBufPointer;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.NullBitmap;
import org.gorpipe.gornew.api.kernels.AggregateKernel;
import org.gorpipe.gornew.api.kernels.CompareOp;
import org.gorpipe.gornew.api.kernels.FilterKernel;
import org.gorpipe.gornew.api.kernels.Kernels;
import org.gorpipe.gornew.api.kernels.PositionKernel;
import org.gorpipe.gornew.api.kernels.RenderKernel;
import org.gorpipe.gornew.api.kernels.RunKernel;

/**
 * What the Arrow model can do over its own buffers that no accessor can express.
 *
 * Two things in particular. Arrow keeps a null count per vector, so counting the non-nulls of a
 * whole column is a subtraction rather than a scan. And a text value is bytes, so two of them can
 * be compared byte for byte — where asking the column costs a String per row, which is what made
 * finding runs of one chromosome expensive under this model.
 *
 * Values are read through the vector rather than the ColumnVector wrapper, which keeps the
 * per-cell interface call out of the loop.
 */
final class ArrowKernels implements AggregateKernel, RunKernel, FilterKernel,
        PositionKernel, org.gorpipe.gornew.api.kernels.KeyKernel,
        org.gorpipe.gornew.api.kernels.RenderKernel, org.gorpipe.gornew.api.kernels.CopyKernel {

    // --- CopyKernel: a text cell moves as the UTF-8 it is stored as ---

    /**
     * Copies a cell held as text — a STRING column, or a numeric one still holding what was read —
     * as its bytes.
     *
     * Without this, a row copied under this model went through the typed accessors, so a number
     * kept as text was parsed and rendered again on the way: "0.3010" came out "0.301". The other
     * models already moved such cells as bytes, so their answers differed from this one's.
     */
    @Override
    public boolean copyCell(ColumnVector src, int srcRow,
                            org.gorpipe.gornew.api.RowModel.BatchBuilder dst, int dstCol, int dstRow) {
        if (src instanceof ArrowColumns.Lines) {
            // A cell of a batch kept as lines is copied from where it lies; laying the whole
            // column out for one cell of it would cost more than the copy.
            if (src.isNull(srcRow)) {
                dst.setNull(dstCol, dstRow);
                return true;
            }
            int len = src.byteLength(srcRow);
            byte[] buf = COPY_SCRATCH.get();
            if (buf.length < len) {
                buf = new byte[Integer.highestOneBit(Math.max(64, len)) * 2];
                COPY_SCRATCH.set(buf);
            }
            src.copyBytes(srcRow, buf, 0);
            dst.setFromText(dstCol, dstRow, buf, 0, len);
            return true;
        }
        if (!(ArrowColumns.vectorOf(src) instanceof org.apache.arrow.vector.VarCharVector v)) return false;
        if (v.isNull(srcRow)) {
            dst.setNull(dstCol, dstRow);
            return true;
        }
        // Arrow to Arrow: the cell goes vector to vector, without a copy out on the way.
        if (dst instanceof ArrowRowModel.ArrowBuilder ab && ab.copyText(dstCol, dstRow, v, srcRow)) {
            return true;
        }
        int start = v.getStartOffset(srcRow);
        int len = v.getEndOffset(srcRow) - start;
        byte[] buf = COPY_SCRATCH.get();
        if (buf.length < len) {
            buf = new byte[Integer.highestOneBit(Math.max(64, len)) * 2];
            COPY_SCRATCH.set(buf);
        }
        v.getDataBuffer().getBytes(start, buf, 0, len);
        dst.setFromText(dstCol, dstRow, buf, 0, len);
        return true;
    }

    /** Per thread, since rows of one batch may be copied from more than one. */
    private static final ThreadLocal<byte[]> COPY_SCRATCH = ThreadLocal.withInitial(() -> new byte[64]);


    static final ArrowKernels INSTANCE = new ArrowKernels();

    private ArrowKernels() {}

    @Override
    public long countNonNull(ColumnVector column, int from, int to) {
        var vector = ArrowColumns.typedVectorOf(column);
        if (vector == null) return Kernels.genericAggregate().countNonNull(column, from, to);
        // Arrow tracks this, so a whole column costs nothing to count.
        if (from == 0 && to == vector.getValueCount()) {
            return (long) vector.getValueCount() - vector.getNullCount();
        }
        if (vector.getNullCount() == 0) return to - from;
        long count = 0;
        for (int i = from; i < to; i++) {
            if (!vector.isNull(i)) count++;
        }
        return count;
    }

    @Override
    public Stats stats(ColumnVector column, int from, int to) {
        if (from >= to) return null;
        var vector = ArrowColumns.typedVectorOf(column);
        if (vector instanceof org.apache.arrow.vector.Float8Vector v && v.getNullCount() == 0) {
            double total = 0;
            double min = v.get(from);
            double max = min;
            boolean nan = false;
            for (int i = from; i < to && !nan; i++) {
                double d = v.get(i);
                nan = Double.isNaN(d);
                total += d;
                if (d < min) min = d;
                else if (d > max) max = d;
            }
            // A NaN is passed over, as old gorpipe's GROUP passes it over; the generic path does.
            if (!nan) return new Stats(to - from, total, min, max);
        }
        if (vector instanceof org.apache.arrow.vector.IntVector v && v.getNullCount() == 0) {
            double total = 0;
            int min = v.get(from);
            int max = min;
            for (int i = from; i < to; i++) {
                int value = v.get(i);
                total += value;
                if (value < min) min = value;
                else if (value > max) max = value;
            }
            return new Stats(to - from, total, min, max);
        }
        if (vector instanceof org.apache.arrow.vector.BigIntVector v && v.getNullCount() == 0) {
            double total = 0;
            long min = v.get(from);
            long max = min;
            for (int i = from; i < to; i++) {
                long value = v.get(i);
                total += value;
                if (value < min) min = value;
                else if (value > max) max = value;
            }
            return new Stats(to - from, total, min, max);
        }
        return Kernels.genericAggregate().stats(column, from, to);
    }


    // --- FilterKernel: the loops that read the vectors directly ---

    @Override
    public boolean compareToConstant(ColumnVector column, CompareOp op, double constant,
                                     int from, int to, boolean[] out, NullBitmap nulls) {
        var vector = ArrowColumns.typedVectorOf(column);
        if (vector instanceof org.apache.arrow.vector.IntVector v && v.getNullCount() == 0
                && constant == Math.rint(constant) && !Double.isInfinite(constant)
                && constant >= Integer.MIN_VALUE && constant <= Integer.MAX_VALUE) {
            int k = (int) constant;
            switch (op) {
                case EQ -> { for (int i = from; i < to; i++) out[i] = v.get(i) == k; }
                case NE -> { for (int i = from; i < to; i++) out[i] = v.get(i) != k; }
                case LT -> { for (int i = from; i < to; i++) out[i] = v.get(i) < k; }
                case LE -> { for (int i = from; i < to; i++) out[i] = v.get(i) <= k; }
                case GT -> { for (int i = from; i < to; i++) out[i] = v.get(i) > k; }
                case GE -> { for (int i = from; i < to; i++) out[i] = v.get(i) >= k; }
            }
            return true;
        }
        if (vector instanceof org.apache.arrow.vector.Float8Vector v && v.getNullCount() == 0) {
            for (int i = from; i < to; i++) {
                out[i] = op.test(v.get(i), constant);
            }
            return true;
        }
        if (vector instanceof org.apache.arrow.vector.BigIntVector v && v.getNullCount() == 0
                && constant == Math.rint(constant) && !Double.isInfinite(constant)) {
            long k = (long) constant;
            for (int i = from; i < to; i++) {
                out[i] = op.matches(java.lang.Long.compare(v.get(i), k));
            }
            return true;
        }
        return Kernels.genericFilter().compareToConstant(column, op, constant, from, to, out, nulls);
    }

    @Override
    public boolean compareColumns(ColumnVector left, CompareOp op, ColumnVector right,
                                  int from, int to, boolean[] out, NullBitmap nulls) {
        var a = ArrowColumns.typedVectorOf(left);
        var b = ArrowColumns.typedVectorOf(right);
        if (a instanceof org.apache.arrow.vector.IntVector x
                && b instanceof org.apache.arrow.vector.IntVector y
                && x.getNullCount() == 0 && y.getNullCount() == 0) {
            for (int i = from; i < to; i++) out[i] = op.matches(Integer.compare(x.get(i), y.get(i)));
            return true;
        }
        if (a instanceof org.apache.arrow.vector.Float8Vector x
                && b instanceof org.apache.arrow.vector.Float8Vector y
                && x.getNullCount() == 0 && y.getNullCount() == 0) {
            for (int i = from; i < to; i++) out[i] = op.test(x.get(i), y.get(i));
            return true;
        }
        return Kernels.genericFilter().compareColumns(left, op, right, from, to, out, nulls);
    }

    @Override
    public boolean compareToText(ColumnVector column, CompareOp op, String constant,
                                 int from, int to, boolean[] out, NullBitmap nulls) {
        var vector = ArrowColumns.vectorOf(column);
        if (vector instanceof org.apache.arrow.vector.VarCharVector v) {
            // The constant's bytes once, then buffer against buffer: no String per row, which is
            // what asking the column for its value would cost under this model.
            byte[] needle = constant.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            boolean ascii = true;
            for (byte bb : needle) {
                if (bb < 0) {
                    ascii = false;
                    break;
                }
            }
            if (!ascii) {
                return Kernels.genericFilter()
                        .compareToText(column, op, constant, from, to, out, nulls);
            }
            org.apache.arrow.memory.ArrowBuf data = v.getDataBuffer();
            for (int i = from; i < to; i++) {
                if (v.isNull(i)) {
                    nulls.setNull(i);
                    continue;
                }
                int start = v.getStartOffset(i);
                int end = v.getEndOffset(i);
                out[i] = op.matches(compareBytes(data, start, end, needle));
            }
            return true;
        }
        return Kernels.genericFilter().compareToText(column, op, constant, from, to, out, nulls);
    }

    /**
     * Orders a buffer range against a byte array, the way String.compareTo orders characters.
     *
     * Only sound while both sides are ASCII, which the caller checks: past that, a byte comparison
     * and a character comparison can disagree.
     */
    private static int compareBytes(org.apache.arrow.memory.ArrowBuf data, int start, int end,
                                    byte[] needle) {
        int len = end - start;
        int n = Math.min(len, needle.length);
        for (int k = 0; k < n; k++) {
            int a = data.getByte(start + k) & 0xff;
            int b = needle[k] & 0xff;
            if (a != b) return a - b;
        }
        return len - needle.length;
    }


    @Override
    public boolean positions(ColumnVector column, int from, int to, long[] dst) {
        var vector = ArrowColumns.typedVectorOf(column);
        if (vector instanceof org.apache.arrow.vector.IntVector v && v.getNullCount() == 0) {
            for (int i = from; i < to; i++) dst[i - from] = v.get(i);
            return true;
        }
        if (vector instanceof org.apache.arrow.vector.BigIntVector v && v.getNullCount() == 0) {
            for (int i = from; i < to; i++) dst[i - from] = v.get(i);
            return true;
        }
        return Kernels.genericPositions().positions(column, from, to, dst);
    }


    // --- KeyKernel: hashing and comparing straight out of the buffers ---

    @Override
    public int hashRow(org.gorpipe.gornew.api.RecordBatch batch, int row, int[] cols) {
        int result = 1;
        for (int col : cols) {
            ColumnVector column = batch.column(col);
            var vector = ArrowColumns.vectorOf(column);
            int h;
            if (vector instanceof org.apache.arrow.vector.VarCharVector v) {
                h = hashText(v, row);
            } else {
                h = org.gorpipe.gornew.api.kernels.KeyKernel.hashCell(column, row, SCRATCH.get());
            }
            result = 31 * result + h;
        }
        return result;
    }

    @Override
    public boolean rowMatches(org.gorpipe.gornew.api.RecordBatch batch, int row, int[] cols,
                              String[] values) {
        for (int i = 0; i < cols.length; i++) {
            ColumnVector column = batch.column(cols[i]);
            var vector = ArrowColumns.vectorOf(column);
            String expected = values[i];
            if (vector instanceof org.apache.arrow.vector.VarCharVector v) {
                if (v.isNull(row)) {
                    if (!expected.isEmpty()) return false;
                    continue;
                }
                if (!textEquals(v, row, expected)) return false;
            } else {
                return Kernels.genericKeys().rowMatches(batch, row, cols, values);
            }
        }
        return true;
    }

    /**
     * The hash String.hashCode would give, computed over the buffer.
     *
     * ASCII only: past that the bytes and the characters differ, so the value is built and asked
     * for its own hash rather than risking a key that hashes one way and compares another.
     */
    private static int hashText(org.apache.arrow.vector.VarCharVector v, int row) {
        if (v.isNull(row)) return 0;
        int start = v.getStartOffset(row);
        int end = v.getEndOffset(row);
        org.apache.arrow.memory.ArrowBuf data = v.getDataBuffer();
        int h = 0;
        for (int p = start; p < end; p++) {
            byte b = data.getByte(p);
            if (b < 0) return new String(v.get(row), java.nio.charset.StandardCharsets.UTF_8).hashCode();
            h = 31 * h + (b & 0xff);
        }
        return h;
    }

    private static boolean textEquals(org.apache.arrow.vector.VarCharVector v, int row,
                                      String expected) {
        int start = v.getStartOffset(row);
        int end = v.getEndOffset(row);
        if (end - start != expected.length()) {
            // Lengths differ in bytes; for ASCII that settles it, and otherwise the comparison
            // below would be wrong anyway, so build the value.
            org.apache.arrow.memory.ArrowBuf buf = v.getDataBuffer();
            for (int p = start; p < end; p++) {
                if (buf.getByte(p) < 0) {
                    return new String(v.get(row), java.nio.charset.StandardCharsets.UTF_8)
                            .equals(expected);
                }
            }
            return false;
        }
        org.apache.arrow.memory.ArrowBuf data = v.getDataBuffer();
        for (int p = 0; p < end - start; p++) {
            byte b = data.getByte(start + p);
            if (b < 0) {
                return new String(v.get(row), java.nio.charset.StandardCharsets.UTF_8)
                        .equals(expected);
            }
            if ((char) (b & 0xff) != expected.charAt(p)) return false;
        }
        return true;
    }

    private static final ThreadLocal<StringBuilder> SCRATCH =
            ThreadLocal.withInitial(StringBuilder::new);


    // --- RenderKernel: straight out of the buffers ---

    @Override
    public int render(ColumnVector column, int row, byte[] dst, int at) {
        var vector = ArrowColumns.vectorOf(column);
        if (vector == null) return RenderKernel.DECLINED;
        if (vector.isNull(row)) return 0;
        if (vector instanceof org.apache.arrow.vector.VarCharVector v) {
            // Already UTF-8: a copy, not a conversion.
            int start = v.getStartOffset(row);
            int end = v.getEndOffset(row);
            org.apache.arrow.memory.ArrowBuf data = v.getDataBuffer();
            data.getBytes(start, dst, at, end - start);
            return end - start;
        }
        if (vector instanceof org.apache.arrow.vector.IntVector v) {
            return org.gorpipe.gornew.api.Digits.write(v.get(row), dst, at);
        }
        if (vector instanceof org.apache.arrow.vector.BigIntVector v) {
            return org.gorpipe.gornew.api.Digits.write(v.get(row), dst, at);
        }
        if (vector instanceof org.apache.arrow.vector.Float8Vector v) {
            return org.gorpipe.gornew.api.Digits.write(v.get(row), dst, at);
        }
        return RenderKernel.DECLINED;
    }

    @Override
    public int upperBound(ColumnVector column, int row) {
        var vector = ArrowColumns.vectorOf(column);
        if (vector instanceof org.apache.arrow.vector.VarCharVector v) {
            return v.isNull(row) ? 0 : v.getEndOffset(row) - v.getStartOffset(row);
        }
        if (vector instanceof org.apache.arrow.vector.IntVector
                || vector instanceof org.apache.arrow.vector.BigIntVector) {
            return 20;
        }
        if (vector instanceof org.apache.arrow.vector.Float8Vector) {
            return org.gorpipe.gornew.api.Digits.MAX_DOUBLE_BYTES;
        }
        return 0;
    }

    @Override
    public int runEnd(ColumnVector column, int from, int to) {
        var vector = ArrowColumns.vectorOf(column);
        if (vector instanceof org.apache.arrow.vector.VarCharVector v && !v.isNull(from)) {
            // Byte for byte against the first value; the pointers are reused, so the whole run is
            // settled without a String anywhere.
            ArrowBufPointer first = new ArrowBufPointer();
            ArrowBufPointer other = new ArrowBufPointer();
            v.getDataPointer(from, first);
            int i = from + 1;
            for (; i < to; i++) {
                if (v.isNull(i)) break;
                v.getDataPointer(i, other);
                if (!first.equals(other)) break;
            }
            return i;
        }
        return Kernels.genericRun().runEnd(column, from, to);
    }
}
