package org.gorpipe.gornew.api;

import org.gorpipe.gornew.api.kernels.AggregateKernel;
import org.gorpipe.gornew.api.kernels.CompareOp;
import org.gorpipe.gornew.api.kernels.CopyKernel;
import org.gorpipe.gornew.api.kernels.FilterKernel;
import org.gorpipe.gornew.api.kernels.Kernels;
import org.gorpipe.gornew.api.kernels.KeyKernel;
import org.gorpipe.gornew.api.kernels.PositionKernel;
import org.gorpipe.gornew.api.kernels.RenderKernel;
import org.gorpipe.gornew.api.kernels.RunKernel;

/**
 * What the heap model can do over its own arrays that no accessor can express.
 *
 * Its values sit in primitive arrays and its nulls in a bitmap, so a sum is a loop over
 * {@code double[]} with no interface call in it and a null count is a popcount per sixty-four rows.
 * Anything this does not recognise — a column from another model, or a text-backed one — falls
 * through to the generic kernel rather than being special-cased here.
 */
final class HeapKernels implements AggregateKernel, RunKernel, FilterKernel, CopyKernel,
        PositionKernel, KeyKernel, RenderKernel {

    static final HeapKernels INSTANCE = new HeapKernels();

    private HeapKernels() {}

    @Override
    public long countNonNull(ColumnVector column, int from, int to) {
        NullBitmap nulls = nullsOf(column);
        if (nulls == null) return Kernels.genericAggregate().countNonNull(column, from, to);
        return (to - from) - nulls.countNulls(from, to);
    }

    @Override
    public Stats stats(ColumnVector column, int from, int to) {
        if (from >= to) return null;
        if (column instanceof DoubleColumn c && !c.anyNull()) {
            Stats s = walk(c.values(), from, to);
            if (s != null) return s;
        }
        if (column instanceof IntColumn c && !c.anyNull()) {
            int[] values = c.values();
            double total = 0;
            int min = values[from];
            int max = min;
            for (int i = from; i < to; i++) {
                int v = values[i];
                total += v;
                if (v < min) min = v;
                else if (v > max) max = v;
            }
            return new Stats(to - from, total, min, max);
        }
        if (column instanceof LongColumn c && !c.anyNull()) {
            long[] values = c.values();
            double total = 0;
            long min = values[from];
            long max = min;
            for (int i = from; i < to; i++) {
                long v = values[i];
                total += v;
                if (v < min) min = v;
                else if (v > max) max = v;
            }
            return new Stats(to - from, total, min, max);
        }
        return Kernels.genericAggregate().stats(column, from, to);
    }

    private static Stats walk(double[] values, int from, int to) {
        double total = 0;
        double min = values[from];
        double max = min;
        for (int i = from; i < to; i++) {
            double d = values[i];
            // A NaN is passed over, as old gorpipe's GROUP passes it over; the generic path does.
            if (Double.isNaN(d)) return null;
            total += d;
            if (d < min) min = d;
            else if (d > max) max = d;
        }
        return new Stats(to - from, total, min, max);
    }

    @Override
    public int runEnd(ColumnVector column, int from, int to) {
        if (column instanceof StringColumn c && !c.isNull(from)) {
            // Identical Strings in a sorted column are usually the same object, so most rows of a
            // run are settled by a reference comparison.
            String first = c.getString(from);
            int i = from + 1;
            for (; i < to; i++) {
                String other = c.getString(i);
                if (other == null || !(other == first || other.equals(first))) break;
            }
            return i;
        }
        return Kernels.genericRun().runEnd(column, from, to);
    }


    // --- FilterKernel: the loops that read the arrays directly ---

    @Override
    public boolean compareToConstant(ColumnVector column, CompareOp op, double constant,
                                     int from, int to, boolean[] out, NullBitmap nulls) {
        if (column instanceof IntColumn c && !c.anyNull()
                && constant == Math.rint(constant) && !Double.isInfinite(constant)
                && constant >= Integer.MIN_VALUE && constant <= Integer.MAX_VALUE) {
            int[] values = c.values();
            int k = (int) constant;
            switch (op) {
                case EQ -> { for (int i = from; i < to; i++) out[i] = values[i] == k; }
                case NE -> { for (int i = from; i < to; i++) out[i] = values[i] != k; }
                case LT -> { for (int i = from; i < to; i++) out[i] = values[i] < k; }
                case LE -> { for (int i = from; i < to; i++) out[i] = values[i] <= k; }
                case GT -> { for (int i = from; i < to; i++) out[i] = values[i] > k; }
                case GE -> { for (int i = from; i < to; i++) out[i] = values[i] >= k; }
            }
            return true;
        }
        if (column instanceof DoubleColumn c && !c.anyNull()) {
            double[] values = c.values();
            for (int i = from; i < to; i++) {
                out[i] = op.test(values[i], constant);
            }
            return true;
        }
        if (column instanceof LongColumn c && !c.anyNull()
                && constant == Math.rint(constant) && !Double.isInfinite(constant)) {
            long[] values = c.values();
            long k = (long) constant;
            for (int i = from; i < to; i++) {
                out[i] = op.matches(java.lang.Long.compare(values[i], k));
            }
            return true;
        }
        return Kernels.genericFilter().compareToConstant(column, op, constant, from, to, out, nulls);
    }

    @Override
    public boolean compareColumns(ColumnVector left, CompareOp op, ColumnVector right,
                                  int from, int to, boolean[] out, NullBitmap nulls) {
        if (left instanceof IntColumn a && right instanceof IntColumn b
                && !a.anyNull() && !b.anyNull()) {
            int[] x = a.values();
            int[] y = b.values();
            for (int i = from; i < to; i++) out[i] = op.matches(Integer.compare(x[i], y[i]));
            return true;
        }
        if (left instanceof DoubleColumn a && right instanceof DoubleColumn b
                && !a.anyNull() && !b.anyNull()) {
            double[] x = a.values();
            double[] y = b.values();
            for (int i = from; i < to; i++) out[i] = op.test(x[i], y[i]);
            return true;
        }
        return Kernels.genericFilter().compareColumns(left, op, right, from, to, out, nulls);
    }

    @Override
    public boolean compareToText(ColumnVector column, CompareOp op, String constant,
                                 int from, int to, boolean[] out, NullBitmap nulls) {
        if (column instanceof TextColumn c) {
            // Bytes against the constant's characters: no String is built per row.
            for (int i = from; i < to; i++) {
                if (c.isNull(i)) {
                    nulls.setNull(i);
                    continue;
                }
                out[i] = op.matches(c.compareToText(i, constant));
            }
            return true;
        }
        return Kernels.genericFilter().compareToText(column, op, constant, from, to, out, nulls);
    }


    @Override
    public boolean positions(ColumnVector column, int from, int to, long[] dst) {
        if (column instanceof IntColumn c && !c.anyNull()) {
            int[] values = c.values();
            for (int i = from; i < to; i++) dst[i - from] = values[i];
            return true;
        }
        if (column instanceof LongColumn c && !c.anyNull()) {
            long[] values = c.values();
            System.arraycopy(values, from, dst, 0, to - from);
            return true;
        }
        return Kernels.genericPositions().positions(column, from, to, dst);
    }


    // --- KeyKernel: hashing and comparing where the values lie ---

    @Override
    public int hashRow(RecordBatch batch, int row, int[] cols) {
        int result = 1;
        for (int col : cols) {
            ColumnVector column = batch.column(col);
            int h;
            if (column instanceof StringColumn c) {
                // Already a String: its own hash, which the JVM caches.
                String value = c.getString(row);
                h = value == null ? 0 : value.hashCode();
            } else if (column instanceof TextColumn c) {
                h = c.textHashCode(row);
            } else {
                h = hashViaGeneric(batch, row, col);
            }
            result = 31 * result + h;
        }
        return result;
    }

    private static int hashViaGeneric(RecordBatch batch, int row, int col) {
        // One column at a time through the shared helper, so the combining stays in one place.
        return KeyKernel.hashCell(batch.column(col), row, SCRATCH.get());
    }

    @Override
    public boolean rowMatches(RecordBatch batch, int row, int[] cols, String[] values) {
        for (int i = 0; i < cols.length; i++) {
            ColumnVector column = batch.column(cols[i]);
            String expected = values[i];
            if (column instanceof StringColumn c) {
                String value = c.getString(row);
                if (value == null ? !expected.isEmpty() : !value.equals(expected)) return false;
            } else if (column instanceof TextColumn c) {
                if (c.isNull(row) ? !expected.isEmpty() : c.compareToText(row, expected) != 0) {
                    return false;
                }
            } else {
                return Kernels.genericKeys().rowMatches(batch, row, cols, values);
            }
        }
        return true;
    }

    private static final ThreadLocal<StringBuilder> SCRATCH =
            ThreadLocal.withInitial(StringBuilder::new);


    // --- CopyKernel: a value that is still text moves as text ---

    @Override
    public boolean copyCell(ColumnVector src, int srcRow, RowModel.BatchBuilder dst,
                            int dstCol, int dstRow) {
        if (src instanceof TextColumn c) {
            if (c.isNull(srcRow)) {
                dst.setNull(dstCol, dstRow);
                return true;
            }
            // Parsing it here only to render it again on the other side would cost twice and
            // lose the spelling the file had. The bytes go across from where they lie: the
            // column's block is never written once built, so no scratch copy is needed.
            dst.setFromText(dstCol, dstRow, c.block(), c.startOf(srcRow), c.endOf(srcRow));
            return true;
        }
        return false;
    }


    // --- RenderKernel: straight to bytes for the columns that already hold them ---

    @Override
    public int render(ColumnVector column, int row, byte[] dst, int at) {
        if (column.isNull(row)) return 0;
        if (column instanceof TextColumn c) {
            // Already the bytes an output stream wants.
            return c.copyBytes(row, dst, at);
        }
        if (column instanceof IntColumn c) {
            return Digits.write(c.values()[row], dst, at);
        }
        if (column instanceof LongColumn c) {
            return Digits.write(c.values()[row], dst, at);
        }
        if (column instanceof DoubleColumn c) {
            return Digits.write(c.values()[row], dst, at);
        }
        if (column instanceof StringColumn c) {
            String value = c.getString(row);
            if (value == null) return 0;
            return Utf8Bytes.encode(value, 0, value.length(), dst, at);
        }
        return RenderKernel.DECLINED;
    }

    @Override
    public int upperBound(ColumnVector column, int row) {
        if (column instanceof TextColumn c) return c.byteLength(row);
        if (column instanceof IntColumn || column instanceof LongColumn) return 20;
        if (column instanceof DoubleColumn) return Digits.MAX_DOUBLE_BYTES;
        if (column instanceof StringColumn c) {
            String value = c.getString(row);
            return value == null ? 0 : Utf8Bytes.maxEncodedLength(value.length());
        }
        return 0;
    }

    /** The bitmap behind a heap column, or null when the column is not one. */
    private static NullBitmap nullsOf(ColumnVector column) {
        if (column instanceof StringColumn c) return c.nulls();
        if (column instanceof IntColumn c) return c.nulls();
        if (column instanceof LongColumn c) return c.nulls();
        if (column instanceof DoubleColumn c) return c.nulls();
        if (column instanceof BooleanColumn c) return c.nulls();
        if (column instanceof TextColumn c) return c.nulls();
        return null;
    }
}
