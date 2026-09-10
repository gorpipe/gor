package org.gorpipe.gornew.api.kernels;

import org.gorpipe.gornew.api.ColumnVector;

/**
 * The kernels a model gets for free: correct for any column, and no faster than reading it cell by
 * cell.
 *
 * An operator asks its model for a kernel and falls back to these, so it has one code path either
 * way and a model only implements what it can actually do better.
 */
public final class Kernels {

    private static final Generic GENERIC = new Generic();

    private Kernels() {}

    public static AggregateKernel genericAggregate() {
        return GENERIC;
    }

    public static RunKernel genericRun() {
        return GENERIC;
    }

    private static final class Generic implements AggregateKernel, RunKernel {

        @Override
        public long countNonNull(ColumnVector column, int from, int to) {
            long count = 0;
            for (int i = from; i < to; i++) {
                if (!column.isNull(i)) count++;
            }
            return count;
        }

        @Override
        public Stats stats(ColumnVector column, int from, int to) {
            double total = 0;
            double min = 0;
            double max = 0;
            long count = 0;
            for (int i = from; i < to; i++) {
                if (column.isNull(i)) continue;
                double d = column.getDouble(i);
                total += d;
                if (count == 0) {
                    min = d;
                    max = d;
                } else {
                    if (d < min) min = d;
                    if (d > max) max = d;
                }
                count++;
            }
            return count == 0 ? null : new Stats(count, total, min, max);
        }

        @Override
        public int runEnd(ColumnVector column, int from, int to) {
            boolean firstNull = column.isNull(from);
            int i = from + 1;
            if (firstNull) {
                while (i < to && column.isNull(i)) i++;
                return i;
            }
            for (; i < to; i++) {
                if (column.isNull(i) || column.compareString(from, column, i) != 0) break;
            }
            return i;
        }
    }
}
