package org.gorpipe.gornew.api;

import java.util.List;

public interface Partition {
    Schema schema();

    CloseableBatchIterator scan(List<String> projection);
}
