package org.gorpipe.gornew.physical;

import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.RowModel;
import org.gorpipe.gornew.api.Schema;

/**
 * A growable column-oriented store of rows, for operators that have to materialize their whole
 * input — SORT above all.
 *
 * Buffering rows as {@code Object[]} costs one array per row plus a box per numeric cell: a
 * five-column numeric sort of a million rows allocates a million arrays and five million boxes
 * before it compares anything. Here each column is one primitive array that grows by doubling, so
 * the whole buffer is a handful of allocations regardless of row count, and nothing is boxed.
 *
 * Rows are never moved. Sorting produces a permutation of row indexes instead, which is what
 * {@link IndexSort} orders.
 */
final class RowBuffer {

    private static final int MIN_CAPACITY = 1024;

    private final Schema schema;
    private final DataType[] types;
    /** One typed array per column: String[], int[], long[], double[] or boolean[]. */
    private final Object[] columns;
    /** One bitset per column marking null cells. */
    private final long[][] nulls;

    /**
     * Which columns are held as the text they were read as, and the bytes holding them.
     *
     * A column that still holds its characters is buffered as those characters rather than
     * parsed: parsing on the way in and rendering on the way out costs twice and loses the
     * value's own spelling, so a sorted file came back with "0.3010" turned into "0.301" and
     * "007" into "7" while a plain scan of it did not.
     */
    private final boolean[] asText;
    private final byte[][] text;
    /** One offset per cell, plus the end of the last: a cell's length is the next offset. */
    private final int[][] textStarts;
    private final int[] textUsed;
    private boolean[] decided;
    /**
     * The position column's value per row, parsed once when it arrives.
     *
     * A sort asks for it on every comparison, which is more than once per row; parsing the text
     * each time would hand back in the comparison what holding the text saved on the way in.
     */
    private long[] positions;

    private int capacity;
    private int size;
    /** Characters held by the text columns, for the caller's memory accounting. */
    private long textChars;

    /**
     * A buffer without the parsed positions a sort compares on, for one nothing orders by
     * position — JOIN's, whose rows all share one.
     */
    static RowBuffer withoutPositions(Schema schema, int capacity) {
        RowBuffer b = new RowBuffer(schema, capacity);
        b.cachePositions = false;
        return b;
    }

    /** Whether a text-held position is parsed once as rows arrive, for {@link #positionOf}. */
    private boolean cachePositions = true;

    RowBuffer(Schema schema, int initialCapacity) {
        this.schema = schema;
        int n = schema.size();
        this.types = new DataType[n];
        this.columns = new Object[n];
        this.nulls = new long[n][];
        this.capacity = Math.max(MIN_CAPACITY, initialCapacity);
        this.asText = new boolean[n];
        this.text = new byte[n][];
        this.textStarts = new int[n][];
        this.textUsed = new int[n];
        this.decided = new boolean[n];
        for (int c = 0; c < n; c++) {
            types[c] = schema.field(c).type();
            columns[c] = newArray(types[c], capacity);
            nulls[c] = new long[(capacity + 63) >>> 6];
        }
    }

    Schema schema() {
        return schema;
    }

    int size() {
        return size;
    }

    void clear() {
        // The arrays stay; only the cells written next time are read. Null bits are only ever
        // set, so the words the held rows used are zeroed — and only those: every bit past the
        // last row is already zero, since a grown bitmap is padded with zeros and each clear
        // zeroes what the rows before it used. Zeroing the whole capacity instead cost a join,
        // which clears once per key, a quarter of its time.
        int words = (size + 63) >>> 6;
        for (int c = 0; c < nulls.length; c++) {
            java.util.Arrays.fill(nulls[c], 0, words, 0L);
            textUsed[c] = 0;
        }
        size = 0;
        textChars = 0;
    }

    /**
     * Roughly how much memory the buffered rows occupy.
     *
     * Used to decide when to spill. A row count says nothing about size — a hundred thousand rows
     * of seven narrow columns is a few megabytes, the same count of forty columns is fifty — so a
     * threshold in rows either spills far too eagerly on narrow data or not soon enough on wide.
     * Approximate on purpose: the fixed-width columns are exact, and text counts two bytes a
     * character plus a rough object header, which is close enough to choose between memory and
     * disk.
     */
    long estimatedBytes() {
        long total = 0;
        for (int c = 0; c < types.length; c++) {
            if (asText[c]) {
                total += textUsed[c] + 4L * size;
                continue;
            }
            total += (long) size * switch (types[c]) {
                case INT -> 4;
                case LONG, DOUBLE -> 8;
                case BOOLEAN -> 1;
                case STRING -> 48; // reference plus String and array headers
            };
        }
        return total + textChars * 2;
    }

    /** Appends every row of {@code batch}, copying values by type. */
    void addAll(RecordBatch batch) {
        int n = batch.rowCount();
        ensureCapacity(size + n);
        for (int c = 0; c < types.length; c++) {
            ColumnVector v = batch.column(c);
            int base = size;
            if (decideText(c, v)) {
                for (int r = 0; r < n; r++) {
                    if (v.isNull(r)) setNull(c, base + r);
                    appendText(c, base + r, v, r);
                }
                continue;
            }
            switch (types[c]) {
                case STRING -> {
                    String[] dst = (String[]) columns[c];
                    long chars = 0;
                    for (int r = 0; r < n; r++) {
                        if (v.isNull(r)) {
                            setNull(c, base + r);
                        } else {
                            String value = v.getString(r);
                            dst[base + r] = value;
                            chars += value.length();
                        }
                    }
                    textChars += chars;
                }
                case INT -> {
                    int[] dst = (int[]) columns[c];
                    for (int r = 0; r < n; r++) {
                        if (v.isNull(r)) setNull(c, base + r);
                        else dst[base + r] = v.getInt(r);
                    }
                }
                case LONG -> {
                    long[] dst = (long[]) columns[c];
                    for (int r = 0; r < n; r++) {
                        if (v.isNull(r)) setNull(c, base + r);
                        else dst[base + r] = v.getLong(r);
                    }
                }
                case DOUBLE -> {
                    double[] dst = (double[]) columns[c];
                    for (int r = 0; r < n; r++) {
                        if (v.isNull(r)) setNull(c, base + r);
                        else dst[base + r] = v.getDouble(r);
                    }
                }
                case BOOLEAN -> {
                    boolean[] dst = (boolean[]) columns[c];
                    for (int r = 0; r < n; r++) {
                        if (v.isNull(r)) setNull(c, base + r);
                        else dst[base + r] = v.getBoolean(r);
                    }
                }
            }
        }
        size += n;
    }

    /**
     * Settles whether a column is buffered as text, on the first batch that reaches it.
     *
     * Only a column that arrives holding its text qualifies. One holding real numbers — an
     * operator's own output — is buffered as numbers, since rendering those to text and parsing
     * them back would be the very waste this avoids in the other direction.
     */
    private boolean decideText(int col, ColumnVector v) {
        return decideText(col, v.holdsText());
    }

    /** As {@link #decideText(int, ColumnVector)}, for a source that does or does not hold text. */
    private boolean decideText(int col, boolean sourceHoldsText) {
        if (!decided[col]) {
            decided[col] = true;
            if (sourceHoldsText) {
                asText[col] = true;
                text[col] = new byte[Math.max(64, capacity * 8)];
                textStarts[col] = new int[capacity + 1];
                columns[col] = null;
                if (col == 1 && cachePositions) positions = new long[capacity];
            }
        }
        // A later batch whose column is not text — the two sides of a merge, say — falls back to
        // the typed path for its values, which the text path can still hold as their rendering.
        return asText[col];
    }

    /** Appends one cell's bytes, from a column that has them or by rendering what it has. */
    private void appendText(int col, int row, ColumnVector v, int srcRow) {
        int len = v.holdsText() ? v.byteLength(srcRow) : 0;
        byte[] block = ensureText(col, Math.max(len, 32));
        int used = textUsed[col];
        int written;
        if (v.holdsText()) {
            written = v.copyBytes(srcRow, block, used);
        } else if (v.isNull(srcRow)) {
            written = 0;
        } else {
            // Not a text column: render it the way the output would, so the buffer stays uniform.
            StringBuilder sb = new StringBuilder();
            v.appendTo(sb, srcRow);
            block = ensureText(col, org.gorpipe.gornew.api.Utf8Bytes.maxEncodedLength(sb.length()));
            written = org.gorpipe.gornew.api.Utf8Bytes.encode(sb, 0, sb.length(), block, used);
        }
        int[] starts = textStarts[col];
        starts[row] = used;
        starts[row + 1] = used + written;
        textUsed[col] = used + written;
        if (positions != null && col == 1) cachePosition(row);
    }

    /** Appends a cell's bytes as they are, to the row being filled. */
    private void appendTextBytes(int col, int row, byte[] src, int from, int to) {
        int len = to - from;
        byte[] block = ensureText(col, len);
        int used = textUsed[col];
        System.arraycopy(src, from, block, used, len);
        textStarts[col][row] = used;
        textStarts[col][row + 1] = used + len;
        textUsed[col] = used + len;
        if (positions != null && col == 1) cachePosition(row);
    }

    /** Parses the position of a text-held row once, for the comparisons to read. */
    private void cachePosition(int row) {
        positions[row] = isNull(1, row) ? 0 : parseLong(text[1], textStarts[1][row],
                textStarts[1][row + 1]);
    }

    /** Parses digits where they lie; anything else goes the long way round. */
    static long parseLong(byte[] block, int from, int to) {
        if (from >= to) return 0;
        boolean negative = block[from] == '-';
        int k = negative || block[from] == '+' ? from + 1 : from;
        long value = 0;
        for (; k < to; k++) {
            int digit = block[k] - '0';
            if (digit < 0 || digit > 9) {
                return parseIntegral(new String(block, from, to - from,
                        java.nio.charset.StandardCharsets.UTF_8));
            }
            value = value * 10 + digit;
        }
        return negative ? -value : value;
    }

    /**
     * Orders one cell against another buffer's, as text.
     *
     * Two text-held cells are compared where they lie; building a String for each side of every
     * comparison is what a sort does most of, and it is the one thing holding the text must not
     * cost.
     */
    int compareText(int col, int row, RowBuffer other, int otherRow) {
        boolean mine = isNull(col, row);
        boolean theirs = other.isNull(col, otherRow);
        if (mine || theirs) return mine == theirs ? 0 : (mine ? -1 : 1);
        if (asText[col] && other.asText[col]) {
            byte[] a = text[col];
            int af = textStarts[col][row];
            int al = textStarts[col][row + 1] - af;
            byte[] b = other.text[col];
            int bf = other.textStarts[col][otherRow];
            int bl = other.textStarts[col][otherRow + 1] - bf;
            int len = Math.min(al, bl);
            for (int k = 0; k < len; k++) {
                int ca = a[af + k] & 0xff;
                int cb = b[bf + k] & 0xff;
                if (ca != cb) return ca - cb;
            }
            return al - bl;
        }
        return textOf(col, row).compareTo(other.textOf(col, otherRow));
    }

    private byte[] ensureText(int col, int needed) {
        byte[] block = text[col];
        int used = textUsed[col];
        if (used + needed > block.length) {
            int grown = block.length;
            while (used + needed > grown) grown <<= 1;
            block = java.util.Arrays.copyOf(block, grown);
            text[col] = block;
        }
        return block;
    }

    /**
     * Whether column {@code col} holds its cells as the text they were read as: then the cell of
     * {@code row} is the bytes of {@link #textBytes} from {@link #textStart} to {@link #textEnd}.
     */
    boolean holdsText(int col) {
        return asText[col];
    }

    byte[] textBytes(int col) {
        return text[col];
    }

    int textStart(int col, int row) {
        return textStarts[col][row];
    }

    int textEnd(int col, int row) {
        return textStarts[col][row + 1];
    }

    DataType type(int col) {
        return types[col];
    }

    /** A text-held cell as a String, built only where one is genuinely needed. */
    private String textValue(int col, int row) {
        int from = textStarts[col][row];
        int len = textStarts[col][row + 1] - from;
        return new String(text[col], from, len, java.nio.charset.StandardCharsets.UTF_8);
    }

    /** Reserves one row and returns its index, for callers that fill cells themselves. */
    int addRow() {
        ensureCapacity(size + 1);
        return size++;
    }

    /**
     * Appends one row of {@code batch}, returning the index it landed at. A column that arrives
     * holding its text keeps it, as {@link #addAll} does, so a decimal keeps its spelling.
     */
    int addRow(RecordBatch batch, int row) {
        int dst = addRow();
        for (int c = 0; c < types.length; c++) {
            ColumnVector v = batch.column(c);
            if (decideText(c, v)) {
                if (v.isNull(row)) setNull(c, dst);
                appendText(c, dst, v, row);
                continue;
            }
            if (v.isNull(row)) {
                setNull(c, dst);
                continue;
            }
            switch (types[c]) {
                case STRING -> setString(c, dst, v.getString(row));
                case INT -> setInt(c, dst, v.getInt(row));
                case LONG -> setLong(c, dst, v.getLong(row));
                case DOUBLE -> setDouble(c, dst, v.getDouble(row));
                case BOOLEAN -> setBoolean(c, dst, v.getBoolean(row));
            }
        }
        return dst;
    }

    /** Copies one row from another buffer of the same shape, returning the index it landed at. */
    int copyRowFrom(RowBuffer src, int srcRow) {
        int dst = addRow();
        copyRowInto(src, srcRow, this, dst);
        return dst;
    }

    /**
     * Fills {@code dstRow} of {@code dst}, its last row, with {@code srcRow} of {@code src}. Text
     * held by the source is copied as the bytes it is, so a decimal keeps its spelling.
     */
    static void copyRowInto(RowBuffer src, int srcRow, RowBuffer dst, int dstRow) {
        for (int c = 0; c < src.types.length; c++) {
            if (src.asText[c] && dst.decideText(c, true)) {
                boolean isNull = src.isNull(c, srcRow);
                if (isNull) dst.setNull(c, dstRow);
                else dst.clearNull(c, dstRow);
                int from = src.textStarts[c][srcRow];
                dst.appendTextBytes(c, dstRow, src.text[c], from, src.textStarts[c][srcRow + 1]);
                continue;
            }
            if (src.isNull(c, srcRow)) {
                dst.setNull(c, dstRow);
                continue;
            }
            dst.clearNull(c, dstRow);
            switch (src.types[c]) {
                case STRING -> dst.setString(c, dstRow, src.getString(c, srcRow));
                case INT -> dst.setInt(c, dstRow, src.getInt(c, srcRow));
                case LONG -> dst.setLong(c, dstRow, src.getLong(c, srcRow));
                case DOUBLE -> dst.setDouble(c, dstRow, src.getDouble(c, srcRow));
                case BOOLEAN -> dst.setBoolean(c, dstRow, src.getBoolean(c, srcRow));
            }
        }
    }

    /** Writes one cell into {@code dstCol}/{@code dstRow} of a builder. */
    void writeCell(RowModel.BatchBuilder builder, int col, int row, int dstCol, int dstRow) {
        if (isNull(col, row)) {
            builder.setNull(dstCol, dstRow);
            return;
        }
        if (asText[col]) {
            // Straight back out as the bytes it came in as, spelling and all.
            builder.setFromText(dstCol, dstRow, text[col], textStarts[col][row],
                    textStarts[col][row + 1]);
            return;
        }
        switch (types[col]) {
            case STRING -> builder.setString(dstCol, dstRow, getString(col, row));
            case INT -> builder.setInt(dstCol, dstRow, getInt(col, row));
            case LONG -> builder.setLong(dstCol, dstRow, getLong(col, row));
            case DOUBLE -> builder.setDouble(dstCol, dstRow, getDouble(col, row));
            case BOOLEAN -> builder.setBoolean(dstCol, dstRow, getBoolean(col, row));
        }
    }

    // --- cell access ---

    boolean isNull(int col, int row) {
        return (nulls[col][row >>> 6] & (1L << (row & 63))) != 0;
    }

    void setNull(int col, int row) {
        nulls[col][row >>> 6] |= 1L << (row & 63);
    }

    void clearNull(int col, int row) {
        nulls[col][row >>> 6] &= ~(1L << (row & 63));
    }

    String getString(int col, int row) {
        if (asText[col]) return isNull(col, row) ? null : textValue(col, row);
        return ((String[]) columns[col])[row];
    }

    void setString(int col, int row, String v) {
        if (asText[col]) {
            appendString(col, row, v);
            return;
        }
        ((String[]) columns[col])[row] = v;
        if (v != null) textChars += v.length();
    }

    int getInt(int col, int row) {
        if (asText[col]) return (int) getLong(col, row);
        return ((int[]) columns[col])[row];
    }

    void setInt(int col, int row, int v) {
        if (asText[col]) {
            setLong(col, row, v);
            return;
        }
        ((int[]) columns[col])[row] = v;
    }

    long getLong(int col, int row) {
        if (asText[col]) return parseIntegral(textValue(col, row));
        return ((long[]) columns[col])[row];
    }

    void setLong(int col, int row, long v) {
        if (asText[col]) {
            byte[] block = ensureText(col, 24);
            int used = textUsed[col];
            int written = org.gorpipe.gornew.api.Digits.write(v, block, used);
            mark(col, row, used, written);
            return;
        }
        ((long[]) columns[col])[row] = v;
    }

    double getDouble(int col, int row) {
        if (asText[col]) return Double.parseDouble(textValue(col, row));
        return ((double[]) columns[col])[row];
    }

    void setDouble(int col, int row, double v) {
        if (asText[col]) {
            appendString(col, row, Double.toString(v));
            return;
        }
        ((double[]) columns[col])[row] = v;
    }

    boolean getBoolean(int col, int row) {
        if (asText[col]) return Boolean.parseBoolean(textValue(col, row));
        return ((boolean[]) columns[col])[row];
    }

    void setBoolean(int col, int row, boolean v) {
        if (asText[col]) {
            appendString(col, row, Boolean.toString(v));
            return;
        }
        ((boolean[]) columns[col])[row] = v;
    }

    /** Appends a value's characters to a text-held column. */
    private void appendString(int col, int row, String v) {
        if (v == null) {
            mark(col, row, textUsed[col], 0);
            setNull(col, row);
            return;
        }
        byte[] block = ensureText(col, org.gorpipe.gornew.api.Utf8Bytes.maxEncodedLength(v.length()));
        int used = textUsed[col];
        int written = org.gorpipe.gornew.api.Utf8Bytes.encode(v, 0, v.length(), block, used);
        mark(col, row, used, written);
    }

    /** Records where a text-held cell landed. */
    private void mark(int col, int row, int from, int written) {
        int[] starts = textStarts[col];
        starts[row] = from;
        starts[row + 1] = from + written;
        textUsed[col] = from + written;
    }

    /**
     * An integral column may be handed a decimal rendering — a value that travelled through a
     * double column arrives as "42.0" — which is accepted, while a real fraction is not.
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

    /** The key value of a genomic row: its position, as a long. */
    long positionOf(int row) {
        if (positions != null) return positions[row];
        if (asText[1]) return isNull(1, row) ? 0 : getLong(1, row);
        return switch (types[1]) {
            case INT -> getInt(1, row);
            case LONG -> getLong(1, row);
            case DOUBLE -> (long) getDouble(1, row);
            case STRING, BOOLEAN -> 0;
        };
    }

    /**
     * The cell rendered as text, the way {@code Object.toString} rendered it when rows were held
     * as {@code Object[]} — a null cell renders as the empty string, not as null.
     *
     * Only the tie-breaking paths call this, and only for rows that share a chromosome and
     * position, so the allocation is off the hot path.
     */
    String textOf(int col, int row) {
        if (isNull(col, row)) return "";
        if (asText[col]) return textValue(col, row);
        return switch (types[col]) {
            case STRING -> {
                String s = getString(col, row);
                yield s == null ? "" : s;
            }
            case INT -> Integer.toString(getInt(col, row));
            case LONG -> Long.toString(getLong(col, row));
            case DOUBLE -> Double.toString(getDouble(col, row));
            case BOOLEAN -> Boolean.toString(getBoolean(col, row));
        };
    }

    /** The cell as a number; text that is not numeric counts as 0, as in the old engine. */
    double doubleOf(int col, int row) {
        if (isNull(col, row)) return 0;
        if (asText[col]) {
            try {
                return Double.parseDouble(textValue(col, row));
            } catch (NumberFormatException notANumber) {
                return 0;
            }
        }
        return switch (types[col]) {
            case INT -> getInt(col, row);
            case LONG -> getLong(col, row);
            case DOUBLE -> getDouble(col, row);
            case BOOLEAN -> getBoolean(col, row) ? 1 : 0;
            case STRING -> {
                String s = getString(col, row);
                if (s == null) yield 0;
                try {
                    yield Double.parseDouble(s);
                } catch (NumberFormatException e) {
                    yield 0;
                }
            }
        };
    }

    /** Writes one row into a batch builder, by type and without boxing. */
    void writeRow(RowModel.BatchBuilder builder, int row, int dstRow) {
        for (int c = 0; c < types.length; c++) {
            if (isNull(c, row)) {
                builder.setNull(c, dstRow);
                continue;
            }
            if (asText[c]) {
                builder.setFromText(c, dstRow, text[c], textStarts[c][row], textStarts[c][row + 1]);
                continue;
            }
            switch (types[c]) {
                case STRING -> builder.setString(c, dstRow, getString(c, row));
                case INT -> builder.setInt(c, dstRow, getInt(c, row));
                case LONG -> builder.setLong(c, dstRow, getLong(c, row));
                case DOUBLE -> builder.setDouble(c, dstRow, getDouble(c, row));
                case BOOLEAN -> builder.setBoolean(c, dstRow, getBoolean(c, row));
            }
        }
    }

    // --- growth ---

    private void ensureCapacity(int needed) {
        if (needed <= capacity) return;
        int grown = capacity;
        while (grown < needed) grown <<= 1;
        for (int c = 0; c < types.length; c++) {
            if (asText[c]) {
                textStarts[c] = java.util.Arrays.copyOf(textStarts[c], grown + 1);
                if (c == 1 && positions != null) {
                    positions = java.util.Arrays.copyOf(positions, grown);
                }
            } else {
                columns[c] = grow(types[c], columns[c], grown);
            }
            nulls[c] = java.util.Arrays.copyOf(nulls[c], (grown + 63) >>> 6);
        }
        capacity = grown;
    }

    private static Object newArray(DataType type, int n) {
        return switch (type) {
            case STRING -> new String[n];
            case INT -> new int[n];
            case LONG -> new long[n];
            case DOUBLE -> new double[n];
            case BOOLEAN -> new boolean[n];
        };
    }

    private static Object grow(DataType type, Object array, int n) {
        return switch (type) {
            case STRING -> java.util.Arrays.copyOf((String[]) array, n);
            case INT -> java.util.Arrays.copyOf((int[]) array, n);
            case LONG -> java.util.Arrays.copyOf((long[]) array, n);
            case DOUBLE -> java.util.Arrays.copyOf((double[]) array, n);
            case BOOLEAN -> java.util.Arrays.copyOf((boolean[]) array, n);
        };
    }
}
