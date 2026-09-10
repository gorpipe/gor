package org.gorpipe.gornew.arrow;

import org.apache.arrow.memory.util.ArrowBufPointer;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.kernels.AggregateKernel;
import org.gorpipe.gornew.api.kernels.Kernels;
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
final class ArrowKernels implements AggregateKernel, RunKernel {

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
