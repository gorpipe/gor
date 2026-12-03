package org.gorpipe.gornew.line;

import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.Digits;
import org.gorpipe.gornew.api.NullBitmap;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.RowModel;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.api.Utf8Bytes;

import java.util.List;
import java.util.Optional;

/**
 * A row-oriented model: a batch is the lines it was read as, kept whole.
 *
 * The other two models take a row apart on the way in and put it back together on the way out.
 * That is what makes a query touching three columns of forty cheap, and it is also why a query
 * touching all forty is dearer than the old engine, which keeps a row as one string and passes it
 * along. This model is the other side of that trade: every row's fields sit next to each other in
 * one block, tab-separated, so a row can be copied, compared or written out in a single move,
 * while reaching a particular column costs an offset lookup rather than an array index.
 *
 * Values are held as their text, whatever the declared type — the same lazy parse the heap model
 * applies to numeric columns, here applied to all of them, since text is what a line is made of.
 * An operator writing a computed number renders it once on the way in rather than on the way out.
 *
 * Cells are appended in the order a reader writes them, which is row by row. A writer that fills
 * a column at a time is still correct: the builder notices the first out-of-order write and holds
 * the cells separately until it can lay them out at build time.
 */
public final class LineRowModel implements RowModel {

    public LineRowModel() {}

    @Override
    public String name() {
        return "line";
    }

    @Override
    public RecordBatch wrap(Schema schema, List<ColumnVector> columns, int rowCount) {
        // Columns from elsewhere are taken as they are. A batch that has had a computed column
        // added is no longer one block of lines, and pretending otherwise would mean copying the
        // whole thing to add one column.
        return RecordBatch.of(schema, columns, rowCount);
    }

    @Override
    public boolean prefersRowOrder() {
        return true;
    }

    @Override
    public <K> Optional<K> kernel(Class<K> type) {
        return LineKernels.of(type);
    }

    @Override
    public BatchBuilder newBuilder(Schema schema, int capacity) {
        return new LineBuilder(schema, capacity);
    }

    /**
     * Builds one batch of lines.
     *
     * The fast path is a reader's: cell after cell, row after row, each one appended to the block
     * as the bytes it already is. Anything written out of that order — an operator filling a
     * column at a time — switches the builder to holding cells separately, and the block is laid
     * out at {@link #build}.
     */
    private static final class LineBuilder implements BatchBuilder {

        private final Schema schema;
        private final int width;
        private final int capacity;
        private final DataType[] types;

        private byte[] block;
        private int used;
        private final int[] rowStart;
        private final int[] ends;
        private final NullBitmap nulls;

        /** Where the next cell is expected: the order a reader writes in. */
        private int nextRow;
        private int nextCol;

        /** Set once a cell arrives out of order; cells then wait here for {@link #build}. */
        private byte[][] scattered;

        /** Scratch for rendering a number or encoding a String before it is appended. */
        private byte[] scratch = new byte[64];

        LineBuilder(Schema schema, int capacity) {
            this.schema = schema;
            this.width = schema.size();
            this.capacity = capacity;
            this.types = new DataType[width];
            for (int c = 0; c < width; c++) types[c] = schema.field(c).type();
            // Eight bytes a field to start with, which covers a genomic number; it grows from there.
            this.block = new byte[Math.max(256, capacity * width * 8)];
            this.rowStart = new int[capacity + 1];
            this.ends = new int[capacity * width];
            this.nulls = new NullBitmap(capacity * width);
        }

        // --- writing ---

        @Override
        public void setString(int col, int row, String value) {
            if (value == null) {
                setNull(col, row);
                return;
            }
            int max = Utf8Bytes.maxEncodedLength(value.length());
            byte[] buf = scratch(max);
            int len = Utf8Bytes.encode(value, 0, value.length(), buf, 0);
            put(col, row, buf, 0, len, false);
        }

        @Override
        public void setInt(int col, int row, int value) {
            setLong(col, row, value);
        }

        @Override
        public void setLong(int col, int row, long value) {
            byte[] buf = scratch(24);
            int len = Digits.write(value, buf, 0);
            put(col, row, buf, 0, len, false);
        }

        /** Reused to render a decimal. */
        private final StringBuilder doubleText = new StringBuilder(32);

        @Override
        public void setDouble(int col, int row, double value) {
            // Rendered here rather than on the way out, which is the model's whole idea: the value
            // is text from now on, and reading it back as a number parses what was written.
            // Into a reused builder: Double.toString makes a String, and on recent Java a byte
            // array behind it, for every value.
            StringBuilder text = doubleText;
            text.setLength(0);
            text.append(value);
            int len = text.length();
            byte[] buf = scratch(len);
            for (int i = 0; i < len; i++) buf[i] = (byte) text.charAt(i);
            put(col, row, buf, 0, len, false);
        }

        @Override
        public void setBoolean(int col, int row, boolean value) {
            byte[] buf = value ? TRUE : FALSE;
            put(col, row, buf, 0, buf.length, false);
        }

        private static final byte[] TRUE = {'t', 'r', 'u', 'e'};
        private static final byte[] FALSE = {'f', 'a', 'l', 's', 'e'};

        @Override
        public void setNull(int col, int row) {
            put(col, row, EMPTY, 0, 0, true);
        }

        private static final byte[] EMPTY = new byte[0];

        @Override
        public void setFromText(int col, int row, String text) {
            if (text == null || text.isEmpty()) {
                setNull(col, row);
                return;
            }
            setString(col, row, text);
        }

        @Override
        public void setFromText(int col, int row, CharSequence line, int from, int to) {
            if (from >= to) {
                setNull(col, row);
                return;
            }
            byte[] buf = scratch(Utf8Bytes.maxEncodedLength(to - from));
            int len = Utf8Bytes.encode(line, from, to, buf, 0);
            put(col, row, buf, 0, len, false);
        }

        /**
         * The reader's path: the field's bytes go in as they stand.
         *
         * This is what the model is for. The file holds UTF-8, the block holds UTF-8, and the
         * field is copied from one to the other without being looked at.
         */
        @Override
        public void setFromText(int col, int row, byte[] line, int from, int to) {
            if (from >= to) {
                setNull(col, row);
                return;
            }
            put(col, row, line, from, to - from, false);
        }

        // --- placing a cell ---

        private void put(int col, int row, byte[] src, int from, int len, boolean isNull) {
            if (scattered == null && row == nextRow && col == nextCol) {
                append(col, row, src, from, len, isNull);
                if (++nextCol == width) {
                    nextCol = 0;
                    nextRow++;
                }
                return;
            }
            if (scattered == null) scatter();
            int idx = row * width + col;
            scattered[idx] = len == 0 ? EMPTY : java.util.Arrays.copyOfRange(src, from, from + len);
            if (isNull) nulls.setNull(idx);
        }

        @Override
        public boolean appendLine(int row, byte[] src, int from, int[] srcEnds, int endsAt) {
            if (scattered != null || row != nextRow || nextCol != 0 || width == 0) return false;
            appendSpan(row, src, from, srcEnds, endsAt, null, 0);
            return true;
        }

        @Override
        public boolean copyRow(RecordBatch src, int srcRow, int dstRow) {
            if (!(src instanceof LineRecordBatch l) || l.width != width
                    || scattered != null || dstRow != nextRow || nextCol != 0 || width == 0) {
                return false;
            }
            // The source's own null bits: a line may hold an empty cell that is not null.
            appendSpan(dstRow, l.block, l.rowStart[srcRow], l.ends, srcRow * width, l.nulls,
                    srcRow * width);
            return true;
        }

        /**
         * Appends a whole row, its cells already side by side with tabs between, in one copy;
         * the cell ends are moved over from the source. Null bits come from {@code srcNulls}
         * when given, and otherwise an empty cell is null.
         */
        private void appendSpan(int row, byte[] src, int from, int[] srcEnds, int endsAt,
                                NullBitmap srcNulls, int nullsAt) {
            int len = srcEnds[endsAt + width - 1] - from;
            ensure(len);
            rowStart[row] = used;
            System.arraycopy(src, from, block, used, len);
            int shift = used - from;
            int base = row * width;
            int cellStart = from;
            for (int c = 0; c < width; c++) {
                int end = srcEnds[endsAt + c];
                ends[base + c] = end + shift;
                boolean isNull = srcNulls != null ? srcNulls.isNull(nullsAt + c) : end == cellStart;
                if (isNull) nulls.setNull(base + c);
                cellStart = end + 1;
            }
            used += len;
            nextRow++;
        }

        /** Appends a cell at the end of the block, where the next one belongs. */
        private void append(int col, int row, byte[] src, int from, int len, boolean isNull) {
            ensure(len + 1);
            if (col == 0) {
                rowStart[row] = used;
            } else {
                block[used++] = '\t';
            }
            if (len > 0) System.arraycopy(src, from, block, used, len);
            used += len;
            ends[row * width + col] = used;
            if (isNull) nulls.setNull(row * width + col);
        }

        /**
         * Moves what has been written into per-cell arrays, so writes can arrive in any order.
         *
         * Reached when an operator fills a column at a time rather than a row at a time. The
         * layout is rebuilt at {@link #build}; nothing downstream can tell the difference.
         */
        private void scatter() {
            scattered = new byte[capacity * width][];
            for (int r = 0; r < nextRow + 1 && r < capacity; r++) {
                int lastCol = r == nextRow ? nextCol : width;
                for (int c = 0; c < lastCol; c++) {
                    int idx = r * width + c;
                    int start = c == 0 ? rowStart[r] : ends[idx - 1] + 1;
                    int end = ends[idx];
                    scattered[idx] = java.util.Arrays.copyOfRange(block, start, end);
                }
            }
            used = 0;
        }

        private byte[] scratch(int needed) {
            if (scratch.length < needed) {
                scratch = new byte[Integer.highestOneBit(Math.max(64, needed)) * 2];
            }
            return scratch;
        }

        private void ensure(int extra) {
            if (used + extra <= block.length) return;
            int grown = block.length;
            while (used + extra > grown) grown <<= 1;
            block = java.util.Arrays.copyOf(block, grown);
        }

        // --- finishing ---

        @Override
        public RecordBatch build(int rowCount) {
            if (scattered != null) assemble(rowCount);
            return new LineRecordBatch(schema, block, rowStart, ends, nulls, rowCount);
        }

        /** Lays the held cells out as lines, which is what every reader wrote directly. */
        private void assemble(int rowCount) {
            used = 0;
            for (int r = 0; r < rowCount; r++) {
                rowStart[r] = used;
                for (int c = 0; c < width; c++) {
                    byte[] cell = scattered[r * width + c];
                    int len = cell == null ? 0 : cell.length;
                    ensure(len + 1);
                    if (c > 0) block[used++] = '\t';
                    if (len > 0) System.arraycopy(cell, 0, block, used, len);
                    used += len;
                    ends[r * width + c] = used;
                    // A cell nobody wrote reads back as null, as it does under every model.
                    if (cell == null) nulls.setNull(r * width + c);
                }
            }
            scattered = null;
        }

        @Override
        public void close() {
            // Heap arrays; the collector does the work.
        }
    }
}
