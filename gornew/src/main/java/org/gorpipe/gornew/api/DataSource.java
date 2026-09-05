package org.gorpipe.gornew.api;

import java.util.List;

public interface DataSource {
    Schema schema();

    List<Partition> partitions();

    default int preferredBatchSize() {
        return 1024;
    }
}
