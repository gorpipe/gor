package org.gorpipe.gornew.api;

import java.util.List;

public interface Partition {
    Schema schema();

    /** Scans under the default row model. */
    CloseableBatchIterator scan(List<String> projection);

    /**
     * Scans building batches in {@code model}. Any source that materializes batches should
     * override this; the default is for sources whose batches are already fixed, such as an
     * in-memory table used as a test fixture.
     */
    default CloseableBatchIterator scan(List<String> projection, RowModel model) {
        return scan(projection);
    }

    /**
     * Scans building batches of at most {@code batchRows} rows in {@code model}: the query's
     * batch size (see {@link Batches}). A source that builds its batches should override this,
     * and a source that wraps another should pass the size on; the default is for sources whose
     * batches are already fixed, such as an Arrow file or an in-memory table.
     */
    default CloseableBatchIterator scan(List<String> projection, RowModel model, int batchRows) {
        return scan(projection, model);
    }
}
