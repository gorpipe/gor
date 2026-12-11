package org.gorpipe.gornew.api;

public interface ColumnVector {
    DataType type();

    int size();

    boolean isNull(int i);

    String getString(int i);

    /**
     * Appends this row's value to {@code sb} without necessarily building a String for it.
     *
     * The default goes through {@link #getString}, which is free for a column that already holds
     * Strings. A column holding bytes or numbers overrides this so that rendering a row — which is
     * what every text output path does — does not allocate a String per value on the way.
     */
    default void appendTo(StringBuilder sb, int i) {
        if (isNull(i)) return;
        String s = getString(i);
        if (s != null) sb.append(s);
    }

    /**
     * Orders this row's string value against a row of another column, without building Strings.
     *
     * Chromosome comparison is the hottest string operation in the engine: merge and sort compare
     * it on every row. The default materializes both sides; a byte-backed column compares in place.
     */
    default int compareString(int i, ColumnVector other, int otherRow) {
        String a = getString(i);
        String b = other.getString(otherRow);
        if (a == null || b == null) return a == b ? 0 : (a == null ? -1 : 1);
        return a.compareTo(b);
    }

    /**
     * How many characters this row's text has.
     *
     * The default builds the String only to ask its length, which is the whole cost of a function
     * like {@code len}. An Arrow column answers from its offsets when the value is ASCII, touching
     * no data at all.
     */
    default int charLength(int i) {
        String s = getString(i);
        return s == null ? 0 : s.length();
    }

    /**
     * Appends a range of this row's characters to {@code sb}.
     *
     * Lets a string function read its input through a reused builder rather than a String per
     * row: for Arrow that is the difference between reading the buffer and allocating a byte
     * array and a String for every value.
     */
    default void appendRangeTo(StringBuilder sb, int i, int from, int to) {
        String s = getString(i);
        if (s == null) return;
        sb.append(s, Math.max(0, from), Math.min(s.length(), to));
    }

    /**
     * Whether this column's values are still the text they were read as.
     *
     * A numeric column read from a file holds its characters until something asks for a number,
     * which is what lets a value keep its own spelling — "0.3010" rather than "0.301", "007"
     * rather than "7". An operator that buffers rows has to know, or it parses the value on the
     * way in and renders it again on the way out, and the spelling is gone.
     */
    /**
     * Whether any cell might be null; false only when the column knows it has none.
     *
     * Lets the expression evaluator skip the work of reading empty cells the old engine's way for
     * a column that has no empty cells, which is most of them, and keep the kernels' fast paths.
     */
    default boolean mayHaveNulls() {
        return true;
    }

    default boolean holdsText() {
        return false;
    }

    /** How many bytes {@link #copyBytes} would write. Only meaningful when {@link #holdsText}. */
    default int byteLength(int i) {
        return 0;
    }

    /** Copies the value's bytes out, returning how many. Only when {@link #holdsText}. */
    default int copyBytes(int i, byte[] dst, int at) {
        return 0;
    }

    int getInt(int i);

    long getLong(int i);

    double getDouble(int i);

    boolean getBoolean(int i);
}
