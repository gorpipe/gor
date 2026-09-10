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

    private int capacity;
    private int size;
    /** Characters held by the text columns, for the caller's memory accounting. */
    private long textChars;

    RowBuffer(Schema schema, int initialCapacity) {
        this.schema = schema;
        int n = schema.size();
        this.types = new DataType[n];
        this.columns = new Object[n];
        this.nulls = new long[n][];
        this.capacity = Math.max(MIN_CAPACITY, initialCapacity);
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
        // The arrays stay; only the cells written next time are read.
        for (int c = 0; c < nulls.length; c++) {
            java.util.Arrays.fill(nulls[c], 0L);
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

    /** Reserves one row and returns its index, for callers that fill cells themselves. */
    int addRow() {
        ensureCapacity(size + 1);
        return size++;
    }

    /** Appends one row of {@code batch}, returning the index it landed at. */
    int addRow(RecordBatch batch, int row) {
        int dst = addRow();
        for (int c = 0; c < types.length; c++) {
            ColumnVector v = batch.column(c);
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

    /** Overwrites {@code dstRow} of {@code dst} with {@code srcRow} of {@code src}. */
    static void copyRowInto(RowBuffer src, int srcRow, RowBuffer dst, int dstRow) {
        for (int c = 0; c < src.types.length; c++) {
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
        return ((String[]) columns[col])[row];
    }

    void setString(int col, int row, String v) {
        ((String[]) columns[col])[row] = v;
        if (v != null) textChars += v.length();
    }

    int getInt(int col, int row) {
        return ((int[]) columns[col])[row];
    }

    void setInt(int col, int row, int v) {
        ((int[]) columns[col])[row] = v;
    }

    long getLong(int col, int row) {
        return ((long[]) columns[col])[row];
    }

    void setLong(int col, int row, long v) {
        ((long[]) columns[col])[row] = v;
    }

    double getDouble(int col, int row) {
        return ((double[]) columns[col])[row];
    }

    void setDouble(int col, int row, double v) {
        ((double[]) columns[col])[row] = v;
    }

    boolean getBoolean(int col, int row) {
        return ((boolean[]) columns[col])[row];
    }

    void setBoolean(int col, int row, boolean v) {
        ((boolean[]) columns[col])[row] = v;
    }

    /** The key value of a genomic row: its position, as a long. */
    long positionOf(int row) {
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
            columns[c] = grow(types[c], columns[c], grown);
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
