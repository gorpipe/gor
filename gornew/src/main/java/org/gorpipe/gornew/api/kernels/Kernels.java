package org.gorpipe.gornew.api.kernels;

import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.RowModel;
import org.gorpipe.gornew.api.NullBitmap;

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

    public static FilterKernel genericFilter() {
        return GENERIC;
    }

    public static PositionKernel genericPositions() {
        return GENERIC;
    }

    public static KeyKernel genericKeys() {
        return GENERIC;
    }

    public static RenderKernel genericRender() {
        return GENERIC;
    }

    public static CopyKernel genericCopy() {
        return GENERIC;
    }

    private static final class Generic
            implements AggregateKernel, RunKernel, FilterKernel, PositionKernel, KeyKernel,
            RenderKernel, CopyKernel {

        /** Without knowing the storage there is no way across but the typed accessors. */
        @Override
        public boolean copyCell(ColumnVector src, int srcRow, RowModel.BatchBuilder dst,
                                int dstCol, int dstRow) {
            return false;
        }

        /** Nothing generic to offer: without knowing the storage there is no shortcut to bytes. */
        @Override
        public int render(ColumnVector column, int row, byte[] dst, int at) {
            return RenderKernel.DECLINED;
        }

        @Override
        public int upperBound(ColumnVector column, int row) {
            return 0;
        }


        /**
         * Hashes through appendTo rather than getString, so a model holding bytes need not build a
         * String even here. The characters are hashed the way String.hashCode hashes them, which
         * is what the contract requires.
         */
        @Override
        public int hashRow(org.gorpipe.gornew.api.RecordBatch batch, int row, int[] cols) {
            StringBuilder scratch = scratchFor();
            int result = 1;
            for (int col : cols) {
                result = 31 * result + KeyKernel.hashCell(batch.column(col), row, scratch);
            }
            return result;
        }

        @Override
        public boolean rowMatches(org.gorpipe.gornew.api.RecordBatch batch, int row, int[] cols,
                                  String[] values) {
            StringBuilder scratch = scratchFor();
            for (int i = 0; i < cols.length; i++) {
                ColumnVector column = batch.column(cols[i]);
                String expected = values[i];
                if (column.isNull(row)) {
                    if (!expected.isEmpty()) return false;
                    continue;
                }
                scratch.setLength(0);
                column.appendTo(scratch, row);
                if (!sameChars(scratch, expected)) return false;
            }
            return true;
        }

        /**
         * One builder per thread: the kernel is a singleton shared by every query, and two
         * partitions of a PGOR run their group loops at the same time.
         */
        private final ThreadLocal<StringBuilder> scratch = ThreadLocal.withInitial(StringBuilder::new);

        private StringBuilder scratchFor() {
            return scratch.get();
        }

        /** Compares without calling toString, which would allocate on the hot path. */
        private static boolean sameChars(StringBuilder built, String expected) {
            if (built.length() != expected.length()) return false;
            for (int i = 0; i < expected.length(); i++) {
                if (built.charAt(i) != expected.charAt(i)) return false;
            }
            return true;
        }


        /**
         * Reads each position through the column.
         *
         * Still worth doing rather than leaving the caller to read per comparison: getLong parses
         * a text-backed column's digits without building a String, and doing it once per row
         * beats doing it once per comparison.
         */
        @Override
        public boolean positions(ColumnVector column, int from, int to, long[] dst) {
            // A position is a whole number. Declining anything else keeps a caller that asks the
            // wrong thing on the general path instead of failing on a value like 1.5.
            if (!integral(column)) return false;
            for (int i = from; i < to; i++) {
                dst[i - from] = column.isNull(i) ? PositionKernel.NULL_POSITION : column.getLong(i);
            }
            return true;
        }


        /**
         * Compares through the column, but reads an integral column as a long.
         *
         * That is the one thing worth being clever about even here: {@code getDouble} on a column
         * that still holds its text has to build a String, while {@code getLong} parses the digits
         * where they lie. Every model benefits, so it belongs in the generic path rather than being
         * repeated in each one.
         */
        @Override
        public boolean compareToConstant(ColumnVector column, CompareOp op, double constant,
                                         int from, int to, boolean[] out, NullBitmap nulls) {
            // A column with no empty cells — or a view that reads them as the old engine does —
            // that can hand over one array is tested a batch at a time.
            if (!column.mayHaveNulls() && column instanceof org.gorpipe.gornew.api.NumericArrays na) {
                boolean whole = integral(column) && constant == Math.rint(constant)
                        && !Double.isInfinite(constant);
                long[] longs = whole ? na.longValues() : null;
                if (longs != null) {
                    compareLongs(longs, op, (long) constant, from, to, out);
                    return true;
                }
                double[] doubles = whole ? null : na.doubleValues();
                if (doubles != null) {
                    compareDoubles(doubles, op, constant, from, to, out);
                    return true;
                }
            }
            if (integral(column) && constant == Math.rint(constant) && !Double.isInfinite(constant)) {
                long c = (long) constant;
                for (int i = from; i < to; i++) {
                    if (column.isNull(i)) {
                        nulls.setNull(i);
                        continue;
                    }
                    out[i] = op.matches(java.lang.Long.compare(column.getLong(i), c));
                }
                return true;
            }
            for (int i = from; i < to; i++) {
                if (column.isNull(i)) {
                    nulls.setNull(i);
                    continue;
                }
                out[i] = op.test(column.getDouble(i), constant);
            }
            return true;
        }

        /**
         * One loop per operator, so the comparison inside it is a single instruction the JIT can
         * vectorise — a switch on the operator inside the loop stops it doing so.
         */
        private static void compareLongs(long[] v, CompareOp op, long k, int from, int to, boolean[] out) {
            switch (op) {
                case EQ -> { for (int i = from; i < to; i++) out[i] = v[i] == k; }
                case NE -> { for (int i = from; i < to; i++) out[i] = v[i] != k; }
                case LT -> { for (int i = from; i < to; i++) out[i] = v[i] < k; }
                case LE -> { for (int i = from; i < to; i++) out[i] = v[i] <= k; }
                case GT -> { for (int i = from; i < to; i++) out[i] = v[i] > k; }
                case GE -> { for (int i = from; i < to; i++) out[i] = v[i] >= k; }
            }
        }

        /** As {@link #compareLongs}, with the language's operators, so NaN passes only "not equal". */
        private static void compareDoubles(double[] v, CompareOp op, double k, int from, int to, boolean[] out) {
            switch (op) {
                case EQ -> { for (int i = from; i < to; i++) out[i] = v[i] == k; }
                case NE -> { for (int i = from; i < to; i++) out[i] = v[i] != k; }
                case LT -> { for (int i = from; i < to; i++) out[i] = v[i] < k; }
                case LE -> { for (int i = from; i < to; i++) out[i] = v[i] <= k; }
                case GT -> { for (int i = from; i < to; i++) out[i] = v[i] > k; }
                case GE -> { for (int i = from; i < to; i++) out[i] = v[i] >= k; }
            }
        }

        @Override
        public boolean compareColumns(ColumnVector left, CompareOp op, ColumnVector right,
                                      int from, int to, boolean[] out, NullBitmap nulls) {
            boolean integral = integral(left) && integral(right);
            for (int i = from; i < to; i++) {
                if (left.isNull(i) || right.isNull(i)) {
                    nulls.setNull(i);
                    continue;
                }
                out[i] = integral
                        ? op.matches(java.lang.Long.compare(left.getLong(i), right.getLong(i)))
                        : op.test(left.getDouble(i), right.getDouble(i));
            }
            return true;
        }

        @Override
        public boolean compareToText(ColumnVector column, CompareOp op, String constant,
                                     int from, int to, boolean[] out, NullBitmap nulls) {
            for (int i = from; i < to; i++) {
                if (column.isNull(i)) {
                    nulls.setNull(i);
                    continue;
                }
                out[i] = op.matches(column.getString(i).compareTo(constant));
            }
            return true;
        }

        private static boolean integral(ColumnVector column) {
            return column.type() == org.gorpipe.gornew.api.DataType.INT
                    || column.type() == org.gorpipe.gornew.api.DataType.LONG;
        }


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
                // As old gorpipe's GROUP: a cell it reads no number from is passed over.
                double d = org.gorpipe.gornew.api.AsciiDoubles.asOldGorpipe(column, i);
                if (Double.isNaN(d)) continue;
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
