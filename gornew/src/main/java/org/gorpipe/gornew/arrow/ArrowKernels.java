package org.gorpipe.gornew.arrow;

import org.apache.arrow.memory.util.ArrowBufPointer;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.NullBitmap;
import org.gorpipe.gornew.api.kernels.AggregateKernel;
import org.gorpipe.gornew.api.kernels.CompareOp;
import org.gorpipe.gornew.api.kernels.FilterKernel;
import org.gorpipe.gornew.api.kernels.Kernels;
import org.gorpipe.gornew.api.kernels.PositionKernel;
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
final class ArrowKernels
        implements AggregateKernel, RunKernel, FilterKernel, PositionKernel {

    static final ArrowKernels INSTANCE = new ArrowKernels();

    private ArrowKernels() {}

    @Override
    public long countNonNull(ColumnVector column, int from, int to) {
        var vector = ArrowColumns.vectorOf(column);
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
        var vector = ArrowColumns.vectorOf(column);
        if (vector instanceof org.apache.arrow.vector.Float8Vector v && v.getNullCount() == 0) {
            double total = 0;
            double min = v.get(from);
            double max = min;
            for (int i = from; i < to; i++) {
                double d = v.get(i);
                total += d;
                if (d < min) min = d;
                else if (d > max) max = d;
            }
            return new Stats(to - from, total, min, max);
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
        var vector = ArrowColumns.vectorOf(column);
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
                out[i] = op.matches(Double.compare(v.get(i), constant));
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
        var a = ArrowColumns.vectorOf(left);
        var b = ArrowColumns.vectorOf(right);
        if (a instanceof org.apache.arrow.vector.IntVector x
                && b instanceof org.apache.arrow.vector.IntVector y
                && x.getNullCount() == 0 && y.getNullCount() == 0) {
            for (int i = from; i < to; i++) out[i] = op.matches(Integer.compare(x.get(i), y.get(i)));
            return true;
        }
        if (a instanceof org.apache.arrow.vector.Float8Vector x
                && b instanceof org.apache.arrow.vector.Float8Vector y
                && x.getNullCount() == 0 && y.getNullCount() == 0) {
            for (int i = from; i < to; i++) out[i] = op.matches(Double.compare(x.get(i), y.get(i)));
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
        var vector = ArrowColumns.vectorOf(column);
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
