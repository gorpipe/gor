package org.gorpipe.gornew.api;

import java.util.ArrayList;
import java.util.List;

/**
 * The default row model: column vectors backed by Java arrays.
 *
 * Nothing is off-heap, so builders and batches have nothing to release; the close() calls exist
 * only so operator code is identical under a model that does.
 */
public final class HeapRowModel implements RowModel {

    public static final HeapRowModel INSTANCE = new HeapRowModel();

    private HeapRowModel() {}

    @Override
    public String name() {
        return "heap";
    }

    @Override
    public RecordBatch wrap(Schema schema, List<ColumnVector> columns, int rowCount) {
        return new HeapRecordBatch(schema, columns, rowCount);
    }

    @Override
    public BatchBuilder newBuilder(Schema schema, int capacity) {
        return new HeapBuilder(schema, capacity);
    }

    private static final class HeapBuilder implements BatchBuilder {
        private final Schema schema;
        private final int capacity;
        private final Object[] buffers;
        private final NullBitmap[] nulls;

        HeapBuilder(Schema schema, int capacity) {
            this.schema = schema;
            this.capacity = capacity;
            int n = schema.size();
            this.buffers = new Object[n];
            this.nulls = new NullBitmap[n];
            for (int c = 0; c < n; c++) {
                nulls[c] = new NullBitmap(capacity);
                buffers[c] = switch (schema.field(c).type()) {
                    case STRING -> new String[capacity];
                    case INT -> new int[capacity];
                    case LONG -> new long[capacity];
                    case DOUBLE -> new double[capacity];
                    case BOOLEAN -> new boolean[capacity];
                };
            }
        }

        @Override
        public void setString(int col, int row, String value) {
            ((String[]) buffers[col])[row] = value;
        }

        @Override
        public void setInt(int col, int row, int value) {
            ((int[]) buffers[col])[row] = value;
        }

        @Override
        public void setLong(int col, int row, long value) {
            ((long[]) buffers[col])[row] = value;
        }

        @Override
        public void setDouble(int col, int row, double value) {
            ((double[]) buffers[col])[row] = value;
        }

        @Override
        public void setBoolean(int col, int row, boolean value) {
            ((boolean[]) buffers[col])[row] = value;
        }

        @Override
        public void setNull(int col, int row) {
            nulls[col].setNull(row);
        }

        @Override
        public void setFromText(int col, int row, String text) {
            if (text == null || text.isEmpty()) {
                setNull(col, row);
                return;
            }
            switch (schema.field(col).type()) {
                case STRING -> setString(col, row, text);
                case INT -> setInt(col, row, (int) parseIntegral(text));
                case LONG -> setLong(col, row, parseIntegral(text));
                case DOUBLE -> setDouble(col, row, Double.parseDouble(text));
                case BOOLEAN -> setBoolean(col, row, Boolean.parseBoolean(text));
            }
        }

        /**
         * Sets a value from a range of a longer line, parsing where the field lies.
         *
         * Integer and boolean columns never materialize a String this way. DOUBLE and STRING still
         * do: the JDK has no range-parsing double, and a StringColumn holds Strings, so one has to
         * exist either way.
         */
        @Override
        public void setFromText(int col, int row, CharSequence line, int from, int to) {
            if (from >= to) {
                setNull(col, row);
                return;
            }
            switch (schema.field(col).type()) {
                case INT -> setInt(col, row, (int) parseIntegral(line, from, to));
                case LONG -> setLong(col, row, parseIntegral(line, from, to));
                case BOOLEAN -> setBoolean(col, row, isTrue(line, from, to));
                case STRING, DOUBLE -> setFromText(col, row, line.subSequence(from, to).toString());
            }
        }

        /** True when the range spells "true", case-insensitively — what Boolean.parseBoolean accepts. */
        private static boolean isTrue(CharSequence line, int from, int to) {
            if (to - from != 4) return false;
            return (line.charAt(from) | 0x20) == 't'
                    && (line.charAt(from + 1) | 0x20) == 'r'
                    && (line.charAt(from + 2) | 0x20) == 'u'
                    && (line.charAt(from + 3) | 0x20) == 'e';
        }

        /** Range-parsing counterpart of {@link #parseIntegral(String)}. */
        private static long parseIntegral(CharSequence line, int from, int to) {
            try {
                return Long.parseLong(line, from, to, 10);
            } catch (NumberFormatException notAnInteger) {
                return parseIntegral(line.subSequence(from, to).toString());
            }
        }

        /**
         * Parses an integer column's text. Integral columns can be handed a decimal rendering —
         * a LONG value that travelled through a DoubleColumn arrives as "42.0" — so that form is
         * accepted, while text with a real fractional part is still an error.
         */
        private static long parseIntegral(String text) {
            try {
                return Long.parseLong(text);
            } catch (NumberFormatException notAnInteger) {
                double d = Double.parseDouble(text);
                if (d != Math.rint(d) || Double.isInfinite(d)) {
                    throw new NumberFormatException(
                            "Not an integer value for an integral column: " + text);
                }
                return (long) d;
            }
        }

        @Override
        public RecordBatch build(int rowCount) {
            int n = schema.size();
            List<ColumnVector> cols = new ArrayList<>(n);
            for (int c = 0; c < n; c++) {
                NullBitmap nb = rowCount == capacity ? nulls[c] : truncate(nulls[c], rowCount);
                cols.add(switch (schema.field(c).type()) {
                    case STRING -> new StringColumn(trim((String[]) buffers[c], rowCount), nb);
                    case INT -> new IntColumn(trim((int[]) buffers[c], rowCount), nb);
                    case LONG -> new LongColumn(trim((long[]) buffers[c], rowCount), nb);
                    case DOUBLE -> new DoubleColumn(trim((double[]) buffers[c], rowCount), nb);
                    case BOOLEAN -> new BooleanColumn(trim((boolean[]) buffers[c], rowCount), nb);
                });
            }
            return new HeapRecordBatch(schema, cols, rowCount);
        }

        @Override
        public void close() {
            // Heap buffers are reclaimed by the GC.
        }

        private static NullBitmap truncate(NullBitmap src, int n) {
            NullBitmap o = new NullBitmap(n);
            for (int i = 0; i < n; i++) if (src.isNull(i)) o.setNull(i);
            return o;
        }

        private static String[] trim(String[] a, int n) {
            if (n == a.length) return a;
            String[] o = new String[n];
            System.arraycopy(a, 0, o, 0, n);
            return o;
        }

        private static int[] trim(int[] a, int n) {
            if (n == a.length) return a;
            int[] o = new int[n];
            System.arraycopy(a, 0, o, 0, n);
            return o;
        }

        private static long[] trim(long[] a, int n) {
            if (n == a.length) return a;
            long[] o = new long[n];
            System.arraycopy(a, 0, o, 0, n);
            return o;
        }

        private static double[] trim(double[] a, int n) {
            if (n == a.length) return a;
            double[] o = new double[n];
            System.arraycopy(a, 0, o, 0, n);
            return o;
        }

        private static boolean[] trim(boolean[] a, int n) {
            if (n == a.length) return a;
            boolean[] o = new boolean[n];
            System.arraycopy(a, 0, o, 0, n);
            return o;
        }
    }
}
