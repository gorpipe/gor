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

    int getInt(int i);

    long getLong(int i);

    double getDouble(int i);

    boolean getBoolean(int i);
}
