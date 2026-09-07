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
     * Builds a batch from vectors that already exist — an operator reshaping its input, or an
     * expression result being added as a column.
     *
     * A vector this model did not produce may be converted, which can mean copying it. Models that
     * can share a foreign vector should do so: for the heap model this is free, which keeps
     * projection and calc as cheap as they were before the model seam existed.
     */
    RecordBatch wrap(Schema schema, List<ColumnVector> columns, int rowCount);

    /**
     * Builds a batch from vectors that belong to {@code parent}, taking ownership of it: closing
     * the result closes the parent. This is what projection, calc, selection and limit want — they
     * reshape without copying, and the input must stay alive exactly as long as the output does.
     *
     * A model whose vectors cannot outlive their batch overrides this to copy or retain instead.
     */
    default RecordBatch derive(Schema schema, List<ColumnVector> columns, int rowCount, RecordBatch parent) {
        return DerivedRecordBatch.of(schema, columns, rowCount, parent);
    }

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

        /**
         * Same, for a field that is a range of a longer line — which is what a TSV reader has.
         *
         * Taking the range rather than a String means a field can be parsed where it lies: an
         * integer column never materializes a String at all, and a field the projection does not
         * want is never touched. An empty range is a null.
         *
         * The default materializes the range, so a model only overrides this where it pays off.
         */
        default void setFromText(int col, int row, CharSequence line, int from, int to) {
            setFromText(col, row, from >= to ? "" : line.subSequence(from, to).toString());
        }

        /** Finishes the batch with {@code rowCount} rows and transfers ownership to the caller. */
        RecordBatch build(int rowCount);

        @Override
        void close();
    }
}
