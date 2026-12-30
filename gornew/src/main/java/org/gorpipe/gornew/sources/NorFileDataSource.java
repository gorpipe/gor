package org.gorpipe.gornew.sources;

import org.gorpipe.gornew.api.DataSource;
import org.gorpipe.gornew.api.Partition;
import org.gorpipe.gornew.api.Schema;

import java.util.List;

/**
 * Wraps any DataSource and forces genomicOrdered = false on its schema.
 * Used for NOR (non-ordered-relational) sources where Chrom/Pos ordering is not guaranteed.
 */
public final class NorFileDataSource implements DataSource {

    private final DataSource delegate;
    private final Schema schema;

    public NorFileDataSource(DataSource delegate) {
        Schema s = delegate.schema();
        this.schema = new Schema(s.fields(), false);
        this.delegate = delegate;
    }

    /** The source the rows are read from. */
    public DataSource delegate() {
        return delegate;
    }

    @Override
    public Schema schema() {
        return schema;
    }

    @Override
    public boolean norContext() {
        return true;
    }

    @Override
    public List<Partition> partitions() {
        return delegate.partitions();
    }
}
