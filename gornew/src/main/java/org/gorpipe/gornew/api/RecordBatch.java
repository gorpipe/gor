package org.gorpipe.gornew.api;

import java.util.List;

/**
 * A batch of rows in whatever row model the query is running under.
 *
 * Batches are {@link AutoCloseable} because not every model keeps its data on the Java heap —
 * Arrow buffers are off-heap and reference counted, so they have to be released explicitly.
 *
 * <h2>Ownership</h2>
 * {@link CloseableBatchIterator#next()} transfers ownership of the batch to its caller, which must
 * close it. An operator deriving a new batch from an input either copies the data and closes the
 * input, or returns a batch that shares the input's vectors and closes the input as part of its own
 * {@code close()} — see {@link DerivedRecordBatch}. {@code close()} is idempotent, and closing a
 * batch invalidates every {@link ColumnVector} obtained from it.
 *
 * For a heap-backed model {@code close()} does nothing; the contract exists so the same operator
 * code is correct under Arrow.
 */
public interface RecordBatch extends AutoCloseable {

    Schema schema();

    int rowCount();

    List<ColumnVector> columns();

    default ColumnVector column(int i) {
        return columns().get(i);
    }

    default ColumnVector column(String name) {
        int i = schema().indexOf(name);
        if (i < 0) throw new IllegalArgumentException("No column '" + name + "' in schema");
        return columns().get(i);
    }

    /** Releases the batch's buffers. Idempotent; never throws a checked exception. */
    @Override
    void close();

    /**
     * A heap-backed batch. Convenience for tests and for code that has already materialized plain
     * Java arrays; production paths build batches through the query's {@link RowModel} instead.
     */
    static RecordBatch of(Schema schema, List<ColumnVector> columns, int rowCount) {
        return new HeapRecordBatch(schema, columns, rowCount);
    }
}
