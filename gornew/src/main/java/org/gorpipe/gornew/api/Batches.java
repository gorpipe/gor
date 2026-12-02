package org.gorpipe.gornew.api;

/**
 * How many rows a batch holds: the one setting every reader and operator builds its batches to.
 *
 * Every step works on batches of rows, never one row at a time, whether it is gornew's own or an
 * adapter around an old gorpipe command; this says how big they are. 100 to a few thousand rows
 * suits all the row models: big enough that the work per batch outweighs the cost of passing it
 * on, small enough that a batch stays in cache.
 *
 * Set with the system property {@code gornew.batch.size} or {@link #setRows}, before a query
 * starts; it applies to the whole process. An Arrow file is the exception: its batches are the
 * ones it was written with.
 */
public final class Batches {

    public static final int DEFAULT_ROWS = 1024;

    /** Deliberately not volatile: it is read in row loops, and set once before queries run. */
    private static int rows = parse(System.getProperty("gornew.batch.size"));

    private Batches() {}

    /** The number of rows a batch is filled to. */
    public static int rows() {
        return rows;
    }

    /** Sets the number of rows a batch is filled to, for queries started after this. */
    public static void setRows(int n) {
        if (n < 1) throw new IllegalArgumentException("Batch size must be at least 1, got " + n);
        rows = n;
    }

    private static int parse(String value) {
        if (value == null || value.isBlank()) return DEFAULT_ROWS;
        int n = Integer.parseInt(value.trim());
        if (n < 1) throw new IllegalArgumentException("gornew.batch.size must be at least 1, got " + n);
        return n;
    }
}
