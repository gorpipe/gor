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
    @SuppressWarnings("unchecked")
    public <K> java.util.Optional<K> kernel(Class<K> type) {
        if (type == org.gorpipe.gornew.api.kernels.AggregateKernel.class
                || type == org.gorpipe.gornew.api.kernels.RunKernel.class
                || type == org.gorpipe.gornew.api.kernels.FilterKernel.class
                || type == org.gorpipe.gornew.api.kernels.PositionKernel.class
                || type == org.gorpipe.gornew.api.kernels.KeyKernel.class
                || type == org.gorpipe.gornew.api.kernels.RenderKernel.class
                || type == org.gorpipe.gornew.api.kernels.CopyKernel.class) {
            return java.util.Optional.of((K) HeapKernels.INSTANCE);
        }
        return java.util.Optional.empty();
    }

    @Override
    public BatchBuilder newBuilder(Schema schema, int capacity) {
        return new HeapBuilder(schema, capacity);
    }

    /**
     * Builds one batch, deciding a numeric column's representation from the first value written.
     *
     * A reader hands over text, and a numeric column filled that way keeps its characters instead
     * of being parsed: most columns of most queries are never computed on, so parsing on the way
     * in and formatting again on the way out is work for nothing. An operator writing a computed
     * value uses a typed setter and gets a primitive array, as before.
     *
     * Text columns are unaffected: they hold Strings, which is what everything downstream of them
     * expects to share rather than copy.
     */
    private static final class HeapBuilder implements BatchBuilder {
        private final Schema schema;
        private final int capacity;
        /** Each column's declared type, read once: the write path asks per cell. */
        private final DataType[] types;
        private final Object[] buffers;
        private final NullBitmap[] nulls;
        /** Which numeric columns are being held as text, and the bytes they hold. */
        private final boolean[] asText;
        private final byte[][] text;
        /** One offset per cell, plus the end of the last: a cell's length is the next offset. */
        private final int[][] textStarts;
        private final int[] textUsed;
        /** Set once a column's representation is settled. */
        private final boolean[] decided;
        /** How many rows of each column have been written, which a conversion has to carry over. */
        private final int[] filled;

        // --- rows kept as lines ---
        //
        // While every row arrives whole, as a line of text, it is copied once into one block and
        // the columns are views onto their cells there, as the line model keeps them: one copy a
        // row rather than one a cell. Any other write turns the rows so far into cells as usual.

        private static final int NO_ROWS_YET = 0;
        private static final int LINES = 1;
        private static final int CELLS = 2;
        private int mode = NO_ROWS_YET;
        private byte[] lineBlock;
        private int lineUsed;
        /** Where each cell ends; a cell starts one past the previous column's end, or at its row's start. */
        private int[][] cellEnd;
        private int[] rowStart;
        private int[] rowEnd;
        private int lineRows;

        HeapBuilder(Schema schema, int capacity) {
            this.schema = schema;
            this.capacity = capacity;
            int n = schema.size();
            this.types = new DataType[n];
            for (int c = 0; c < n; c++) types[c] = schema.field(c).type();
            this.buffers = new Object[n];
            this.nulls = new NullBitmap[n];
            this.asText = new boolean[n];
            this.text = new byte[n][];
            this.textStarts = new int[n][];
            this.textUsed = new int[n];
            this.decided = new boolean[n];
            this.filled = new int[n];
            for (int c = 0; c < n; c++) {
                // A text column settles on its first value like any other: bytes read from a
                // file stay bytes, held as they are; a String an operator made stays a String.
                nulls[c] = new NullBitmap(capacity);
            }
        }

        /**
         * Settles how a column is held, on its first written value.
         *
         * @param text whether the value is text, which for a numeric column means keeping it as
         *             text rather than parsing it
         */
        private void decide(int col, boolean text) {
            if (decided[col]) return;
            decided[col] = true;
            if (text) {
                asText[col] = true;
                // Eight bytes a cell to start with, which covers a genomic number; it grows from
                // there.
                this.text[col] = new byte[Math.max(64, capacity * 8)];
                this.textStarts[col] = new int[capacity + 1];
            } else {
                buffers[col] = switch (types[col]) {
                    case STRING -> new String[capacity];
                    case INT -> new int[capacity];
                    case LONG -> new long[capacity];
                    case DOUBLE -> new double[capacity];
                    case BOOLEAN -> new boolean[capacity];
                };
            }
        }

        /**
         * Copies a cell's characters into its column's shared bytes.
         *
         * A number is ASCII, so the characters go in one byte each; anything else — a malformed
         * value in a column the schema calls numeric — is encoded as UTF-8.
         */
        private void setText(int col, int row, CharSequence line, int from, int to) {
            decide(col, true);
            if (!asText[col]) convertToText(col);
            int len = to - from;
            byte[] block = ensureText(col, Utf8Bytes.maxEncodedLength(len));
            int used = textUsed[col];
            int written = 0;
            boolean ascii = true;
            for (int i = 0; i < len; i++) {
                char ch = line.charAt(from + i);
                if (ch > 0x7f) {
                    ascii = false;
                    break;
                }
                block[used + i] = (byte) ch;
            }
            written = ascii ? len : Utf8Bytes.encode(line, from, to, block, used);
            markText(col, row, used, written);
        }

        private byte[] ensureText(int col, int needed) {
            byte[] block = text[col];
            int used = textUsed[col];
            if (used + needed > block.length) {
                // Grown to what the rows so far say the whole batch will take, with a margin, so
                // a column of long values is copied once or twice rather than at every doubling.
                int rows = Math.max(1, filled[col]);
                long projected = (long) (used + needed) * capacity / rows;
                long grown = Math.max((long) block.length * 2, projected + projected / 8);
                grown = Math.max(grown, (long) used + needed);
                block = java.util.Arrays.copyOf(block, (int) Math.min(grown, Integer.MAX_VALUE - 8));
                text[col] = block;
            }
            return block;
        }

        @Override
        public void setString(int col, int row, String value) {
            if (mode != CELLS) cells();
            if (types[col] != DataType.STRING && value != null) {
                // A numeric column being handed text: keep the text, unless the column has
                // already settled on numbers, which setText then honours.
                setText(col, row, value, 0, value.length());
                return;
            }
            decide(col, false);
            if (asText[col]) {
                if (value == null) setNull(col, row);
                else setText(col, row, value, 0, value.length());
                return;
            }
            ((String[]) buffers[col])[row] = value;
            if (row >= filled[col]) filled[col] = row + 1;
        }

        @Override
        public void setInt(int col, int row, int value) {
            if (mode != CELLS) cells();
            setLong(col, row, value);
        }

        @Override
        public void setLong(int col, int row, long value) {
            if (mode != CELLS) cells();
            decide(col, false);
            if (asText[col]) {
                // The column settled on text before this value arrived, so it is rendered to
                // match rather than stored in a buffer that was never allocated.
                byte[] block = ensureText(col, 24);
                int used = textUsed[col];
                markText(col, row, used, Digits.write(value, block, used));
                return;
            }
            if (types[col] == DataType.INT) ((int[]) buffers[col])[row] = (int) value;
            else ((long[]) buffers[col])[row] = value;
            if (row >= filled[col]) filled[col] = row + 1;
        }

        @Override
        public void setDouble(int col, int row, double value) {
            if (mode != CELLS) cells();
            decide(col, false);
            if (asText[col]) {
                setText(col, row, Double.toString(value), 0, Double.toString(value).length());
                return;
            }
            ((double[]) buffers[col])[row] = value;
            if (row >= filled[col]) filled[col] = row + 1;
        }

        @Override
        public void setBoolean(int col, int row, boolean value) {
            if (mode != CELLS) cells();
            decide(col, false);
            if (asText[col]) {
                String rendered = Boolean.toString(value);
                setText(col, row, rendered, 0, rendered.length());
                return;
            }
            ((boolean[]) buffers[col])[row] = value;
            if (row >= filled[col]) filled[col] = row + 1;
        }

        /** Records where a text cell landed. */
        private void markText(int col, int row, int from, int written) {
            int[] starts = textStarts[col];
            starts[row] = from;
            starts[row + 1] = from + written;
            textUsed[col] = from + written;
            if (row >= filled[col]) filled[col] = row + 1;
        }

        /**
         * Turns a column that settled on parsed values back into text.
         *
         * The two sides of a merge need not hold a value the same way: one may be a reader's
         * text and the other an operator's number, and they land in the same column. Text has to
         * win, because it is the only one of the two that can carry the other — a number renders
         * into text exactly, while parsing text would lose the spelling the file had, and would
         * leave this model answering differently from the row-oriented one, which has nowhere
         * but text to put a value. What has already been written is rendered and carried over.
         */
        private void convertToText(int col) {
            Object parsed = buffers[col];
            int rows = filled[col];
            asText[col] = true;
            text[col] = new byte[Math.max(64, capacity * 8)];
            textStarts[col] = new int[capacity + 1];
            textUsed[col] = 0;
            buffers[col] = null;
            for (int r = 0; r < rows; r++) {
                if (nulls[col].isNull(r)) {
                    markText(col, r, textUsed[col], 0);
                    continue;
                }
                String rendered = switch (types[col]) {
                    case STRING -> ((String[]) parsed)[r];
                    case INT -> Integer.toString(((int[]) parsed)[r]);
                    case LONG -> java.lang.Long.toString(((long[]) parsed)[r]);
                    case DOUBLE -> java.lang.Double.toString(((double[]) parsed)[r]);
                    case BOOLEAN -> java.lang.Boolean.toString(((boolean[]) parsed)[r]);
                };
                if (rendered == null) {
                    markText(col, r, textUsed[col], 0);
                    continue;
                }
                byte[] block = ensureText(col, Utf8Bytes.maxEncodedLength(rendered.length()));
                int used = textUsed[col];
                markText(col, r, used,
                        Utf8Bytes.encode(rendered, 0, rendered.length(), block, used));
            }
        }

        @Override
        public void setNull(int col, int row) {
            if (mode != CELLS) cells();
            // A null says nothing about how the column should be held, so it does not decide.
            nulls[col].setNull(row);
        }

        /**
         * Text goes in as text, whatever the column's declared type: that is what makes the parse
         * lazy. A value that cannot be parsed is therefore only rejected if something reads it as
         * a number.
         */
        @Override
        public void setFromText(int col, int row, String text) {
            if (mode != CELLS) cells();
            if (text == null || text.isEmpty()) {
                setNull(col, row);
                return;
            }
            if (types[col] == DataType.STRING) setString(col, row, text);
            else setText(col, row, text, 0, text.length());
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
            if (mode != CELLS) cells();
            if (from >= to) {
                setNull(col, row);
                return;
            }
            if (types[col] == DataType.STRING) {
                // A text column holds Strings, so one has to exist.
                setString(col, row, line.subSequence(from, to).toString());
            } else {
                setText(col, row, line, from, to);
            }
        }

        /**
         * Sets a value from a range of bytes, which is the form a text file's reader has them in.
         *
         * The bytes are already UTF-8, so the field is one array copy with nothing looked at, for
         * a text column as for a number held as its text.
         */
        @Override
        public void setFromText(int col, int row, byte[] line, int from, int to) {
            if (mode != CELLS) cells();
            if (from >= to) {
                setNull(col, row);
                return;
            }
            // Bytes are kept as they are, text and numbers alike: a String is only made if
            // something asks for one, and written out the bytes go back as they came.
            setTextBytes(col, row, line, from, to);
        }

        /** Copies a field's bytes into its column's shared bytes, unexamined. */
        private void setTextBytes(int col, int row, byte[] line, int from, int to) {
            decide(col, true);
            if (!asText[col]) convertToText(col);
            int len = to - from;
            byte[] block = ensureText(col, len);
            int used = textUsed[col];
            System.arraycopy(line, from, block, used, len);
            markText(col, row, used, len);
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
        public boolean appendLine(int row, byte[] src, int from, int[] srcEnds, int endsAt) {
            int n = types.length;
            if (mode == CELLS || row != lineRows || n == 0) return false;
            if (mode == NO_ROWS_YET) {
                mode = LINES;
                lineBlock = new byte[Math.max(1 << 12, capacity * 16)];
                cellEnd = new int[n][capacity];
                rowStart = new int[capacity];
                rowEnd = new int[capacity];
            }
            int len = srcEnds[endsAt + n - 1] - from;
            if (lineUsed + len > lineBlock.length) {
                // Grown to what the rows so far project for the batch, so a batch of long lines
                // is copied once or twice rather than at every doubling.
                long projected = (long) (lineUsed + len) * capacity / Math.max(1, lineRows);
                long grown = Math.max(Math.max((long) lineBlock.length * 2, projected + projected / 8),
                        (long) lineUsed + len);
                lineBlock = java.util.Arrays.copyOf(lineBlock, (int) Math.min(grown, Integer.MAX_VALUE - 8));
            }
            System.arraycopy(src, from, lineBlock, lineUsed, len);
            int shift = lineUsed - from;
            int start = from;
            for (int c = 0; c < n; c++) {
                int end = srcEnds[endsAt + c];
                cellEnd[c][row] = end + shift;
                if (end == start) nulls[c].setNull(row);
                start = end + 1;
            }
            rowStart[row] = lineUsed;
            rowEnd[row] = lineUsed + len;
            lineUsed += len;
            lineRows++;
            return true;
        }

        @Override
        public boolean copyRow(RecordBatch src, int srcRow, int dstRow) {
            int n = types.length;
            if (!(src instanceof HeapRecordBatch h) || !h.hasLines() || h.schema().size() != n
                    || mode == CELLS || dstRow != lineRows) {
                return false;
            }
            if (scratchEnds == null) scratchEnds = new int[n];
            for (int c = 0; c < n; c++) {
                scratchEnds[c] = ((TextColumn) h.columns().get(c)).endOf(srcRow);
            }
            return appendLine(dstRow, h.lines(), h.rowStarts()[srcRow], scratchEnds, 0);
        }

        private int[] scratchEnds;

        @Override
        public boolean setTextColumn(int col, byte[] bytes, int[] offsets, NullBitmap colNulls, int rows) {
            if (mode != CELLS) cells();
            if (decided[col] || filled[col] > 0) return false;
            // The bytes become the column's own, as they are: one copy, made by the caller.
            decided[col] = true;
            asText[col] = true;
            text[col] = bytes;
            textStarts[col] = offsets.length >= capacity + 1 ? offsets
                    : java.util.Arrays.copyOf(offsets, capacity + 1);
            textUsed[col] = offsets[rows];
            filled[col] = rows;
            for (int r = 0; r < rows; r++) if (colNulls.isNull(r)) nulls[col].setNull(r);
            return true;
        }

        /** Turns rows kept as lines into cells, before a write that is not a whole line. */
        private void cells() {
            if (mode == CELLS) return;
            boolean hadLines = mode == LINES;
            mode = CELLS;
            if (!hadLines) return;
            for (int r = 0; r < lineRows; r++) {
                for (int c = 0; c < types.length; c++) {
                    int s = c == 0 ? rowStart[r] : cellEnd[c - 1][r] + 1;
                    int e = cellEnd[c][r];
                    if (s == e) setNull(c, r);
                    else setTextBytes(c, r, lineBlock, s, e);
                }
            }
        }

        @Override
        public RecordBatch build(int rowCount) {
            int n = schema.size();
            if (mode == LINES) {
                List<ColumnVector> views = new ArrayList<>(n);
                for (int c = 0; c < n; c++) {
                    NullBitmap nb = rowCount == capacity ? nulls[c] : truncate(nulls[c], rowCount);
                    views.add(c == 0
                            ? new TextColumn(types[c], lineBlock, rowStart, 0, cellEnd[c], rowCount, nb)
                            : new TextColumn(types[c], lineBlock, cellEnd[c - 1], 1, cellEnd[c], rowCount, nb));
                }
                return new HeapRecordBatch(schema, views, rowCount, lineBlock, rowStart, rowEnd);
            }
            List<ColumnVector> cols = new ArrayList<>(n);
            for (int c = 0; c < n; c++) {
                NullBitmap nb = rowCount == capacity ? nulls[c] : truncate(nulls[c], rowCount);
                if (asText[c]) {
                    cols.add(new TextColumn(types[c], text[c], textStarts[c],
                            rowCount, nb));
                    continue;
                }
                // A column nobody wrote to — all nulls — settles on its declared type here.
                decide(c, false);
                cols.add(switch (types[c]) {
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
