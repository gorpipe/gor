package org.gorpipe.gornew.sources;

import org.gorpipe.gornew.api.DataSource;
import org.gorpipe.gornew.api.Partition;
import org.gorpipe.gornew.api.Schema;

import java.util.List;

/**
 * Wraps a single Partition as a one-partition DataSource. Used by the PGOR per-chromosome
 * expansion: each chromosome becomes a sub-plan whose source is one of these.
 */
public final class SinglePartitionDataSource implements DataSource {
    private final Partition partition;
    private final Schema schema;

    public SinglePartitionDataSource(Partition partition, Schema schema) {
        this.partition = partition;
        this.schema = schema;
    }

    @Override
    public Schema schema() {
        return schema;
    }

    @Override
    public List<Partition> partitions() {
        return List.of(partition);
    }
}
