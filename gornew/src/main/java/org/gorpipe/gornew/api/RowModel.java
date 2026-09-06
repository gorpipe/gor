package org.gorpipe.gornew.api;

import java.util.List;

/**
 * The in-memory representation a query uses for its rows.
 *
 * gornew supports more than one so they can be compared: the default heap column vectors, Apache
 * Arrow, and the row-oriented model from old gorpipe. Operators are written once against
 * {@link RecordBatch} and {@link ColumnVector}; the model decides how those are built and how
 * their memory is managed.
 *
 * A model is selected per query — {@code --row-model} on the CLI, {@link ExecutionContext#rowModel()}
 * in the engine — so the same binary can A/B them without a rebuild.
 */
public interface RowModel {

    /** Short name used by {@code --row-model} and in EXPLAIN output, e.g. "heap", "arrow", "oldrow". */
    String name();

    /**
     * Starts a batch of at most {@code capacity} rows. The caller fills it column by column and
     * calls {@link BatchBuilder#build(int)}.
     */
    BatchBuilder newBuilder(Schema schema, int capacity);

    /**
     * Wraps already-built vectors as a batch of this model. Only valid for vectors this model
     * produced; used by operators that reshape a batch without touching its data.
     */
    RecordBatch wrap(Schema schema, List<ColumnVector> columns, int rowCount);

    /** Releases anything the model holds for the query. Idempotent. */
    default void close() {}

    /**
     * Fills one batch. Values are appended per column; a column that is never written at a row
     * index reads back as null.
     *
     * The builder owns its buffers until {@link #build(int)} transfers them to the returned batch.
     * Closing a builder that has not been built releases them.
     */
    interface BatchBuilder extends AutoCloseable {

        void setString(int col, int row, String value);

        void setInt(int col, int row, int value);

        void setLong(int col, int row, long value);

        void setDouble(int col, int row, double value);

        void setBoolean(int col, int row, boolean value);

        void setNull(int col, int row);

        /**
         * Appends a value parsed from text according to the column's declared type; empty or null
         * text becomes a null. This is the hot path for the file readers, which have text in hand
         * and would otherwise parse into a temporary of the wrong shape for the model.
         */
        void setFromText(int col, int row, String text);

        /** Finishes the batch with {@code rowCount} rows and transfers ownership to the caller. */
        RecordBatch build(int rowCount);

        @Override
        void close();
    }
}
