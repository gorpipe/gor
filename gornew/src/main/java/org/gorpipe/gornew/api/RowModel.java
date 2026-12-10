package org.gorpipe.gornew.api;

import java.util.List;
import java.util.Optional;

/**
 * The in-memory representation a query uses for its rows.
 *
 * gornew supports more than one so they can be compared. Operators are written once against
 * {@link RecordBatch} and {@link ColumnVector};
 * the model decides how those are built, how their memory is managed, and — through
 * {@link #kernel} — which operations it can perform over its own storage.
 *
 * Three are built: the default heap column vectors, Apache Arrow, and a row-oriented model that
 * keeps each row as the line it was read as. Whatever registers here has to satisfy
 * {@code RowModelConformanceTest}, which requires every model to answer every query identically.
 *
 * A model is selected per query — {@code --row-model} on the CLI, {@link ExecutionContext#rowModel()}
 * in the engine — so the same binary can A/B them without a rebuild.
 */
public interface RowModel {

    /** Short name used by {@code --row-model} and in EXPLAIN output, e.g. "heap" or "arrow". */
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

    /**
     * A kernel this model implements, if it has one.
     *
     * Operators are written once against {@link RecordBatch} and {@link ColumnVector}, which is
     * what lets one operator serve every model — but some work a model can do far better over its
     * own storage than any accessor allows: counting nulls a word at a time, summing a primitive
     * array, comparing bytes rather than building Strings. Rather than have operators test for
     * concrete column classes, which scatters one model's knowledge across the engine, a model
     * offers kernels and an operator asks for the one it wants, falling back to
     * {@link org.gorpipe.gornew.api.kernels.Kernels} when the answer is empty.
     *
     * @param type the kernel interface wanted
     * @return the model's implementation, or empty to use the generic one
     */
    default <K> Optional<K> kernel(Class<K> type) {
        return Optional.empty();
    }

    /**
     * Whether this model would rather have a batch filled a row at a time.
     *
     * Column at a time is the better order for a model that stores a column together: the type
     * switch and the column lookup leave the row loop, and the writes run down one array. For a
     * model that stores a row together it is the worse order, since a cell cannot be appended
     * until the ones before it in its row have been, and an operator that ignores this makes the
     * model hold every cell separately until it can lay them out.
     *
     * Operators that copy in bulk ask this and pick their loop; correctness does not depend on
     * the answer, only speed.
     */
    default boolean prefersRowOrder() {
        return false;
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

        /**
         * Same again, for a field that is a range of a line still in its read buffer.
         *
         * This is what a reader of a text file actually holds. Handing over characters means the
         * bytes are decoded on the way in and encoded again on the way into the model, since both
         * models store text as UTF-8 — a round trip per cell that changes nothing. Taking the
         * bytes lets a model copy the field as it stands.
         *
         * The default decodes, so a model only overrides this where it pays off.
         */
        default void setFromText(int col, int row, byte[] line, int from, int to) {
            setFromText(col, row, from >= to ? ""
                    : new String(line, from, to - from, java.nio.charset.StandardCharsets.UTF_8));
        }

        /**
         * Writes row {@code row} from a line of tab-separated text in one go: the cells of
         * {@code src} from {@code from}, cell {@code c} ending at {@code ends[endsAt + c]} and the
         * next starting one byte — the tab — after it, for every column of the batch. An empty
         * cell is null, as {@link #setFromText(int, int, byte[], int, int)} has it.
         *
         * Only for a model that can take a line whole — one that holds rows as lines, or lays
         * them out a column at a time when the batch is built — and only for the next row in
         * order; any other declines, writing nothing, and the caller writes the row a cell at a
         * time.
         *
         * @return whether the row was written
         */
        /**
         * Says the rows to come are lines of about {@code bytes} bytes in all, before the first
         * is appended, so that a model holding rows as lines makes room for them once rather
         * than growing, and copying, as they arrive. Only a hint: a model may ignore it.
         */
        default void expectLineBytes(long bytes) {
        }

        default boolean appendLine(int row, byte[] src, int from, int[] ends, int endsAt) {
            return false;
        }

        /**
         * Copies row {@code srcRow} of {@code src} as row {@code dstRow} in one go, if this
         * builder can take it so — a line from a batch of lines of the same width, as the next
         * row. Declines, writing nothing, otherwise.
         *
         * @return whether the row was copied
         */
        default boolean copyRow(RecordBatch src, int srcRow, int dstRow) {
            return false;
        }

        /**
         * Writes a whole text column in one go: row {@code r}'s value is
         * {@code bytes[offsets[r]..offsets[r + 1])}, UTF-8, null where {@code nulls} says so. For
         * a source that holds a column that way — an Arrow file's text — and a model that can take
         * it as it is. Declines, writing nothing, when it cannot; the caller then writes cells.
         *
         * @return whether the column was written
         */
        default boolean setTextColumn(int col, byte[] bytes, int[] offsets, NullBitmap nulls, int rows) {
            return false;
        }

        /**
         * Copies one column over a stretch of picked rows in one go: output row
         * {@code dstFrom + i}, for {@code i} from {@code from} to {@code count}, takes the value
         * of row {@code picks[i] & Integer.MAX_VALUE} of {@code b} when {@code picks[i]} is
         * negative and of {@code a} otherwise. For a model that can move a column's values
         * between its own vectors directly; declines otherwise, writing nothing.
         *
         * @return whether the column was copied
         */
        default boolean copyPickedColumn(int col, ColumnVector a, ColumnVector b, int[] picks,
                                         int from, int count, int dstFrom) {
            return false;
        }

        /** Finishes the batch with {@code rowCount} rows and transfers ownership to the caller. */
        RecordBatch build(int rowCount);

        @Override
        void close();
    }
}
