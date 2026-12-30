package org.gorpipe.gornew.api;

import java.util.Iterator;

public interface CloseableBatchIterator extends Iterator<RecordBatch>, AutoCloseable {
    @Override
    void close();
}
