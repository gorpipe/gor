package org.gorpipe.gornew.api;

/**
 * How many rows a batch holds: the one setting every reader and operator builds its batches to.
 *
 * Every step works on batches of rows, never one row at a time, whether it is gornew's own or an
 * adapter around an old gorpipe command; this says how big they are. 100 to a few thousand rows
 * suits all the row models: big enough that the work per batch outweighs the cost of passing it
 * on, small enough that a batch stays in cache.
 *
 * This is the process default, set with the system property {@code gornew.batch.size} or
 * {@link #setRows}. A query can have its own: its {@code ExecutionContext.defaultBatchSize()},
 * which readers and operators ask for when the query runs ({@code --batch-size} on the CLI). An
 * Arrow file is the exception: its batches are the ones it was written with.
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

    /** Sets the process default, for queries started after this that do not set their own. */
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
