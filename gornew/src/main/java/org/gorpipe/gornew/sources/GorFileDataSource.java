package org.gorpipe.gornew.sources;

import org.gorpipe.gornew.api.DataSource;
import org.gorpipe.gornew.api.Partition;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.api.SupportsRangePushdown;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Native reader for plain `.gor` files (tab-separated with a `#Chrom\tPos\t...` header).
 * Bypasses the old GenomicIterator / PluggableGorDriver pipeline.
 */
public final class GorFileDataSource implements DataSource, SupportsRangePushdown {

    private final TsvFileDataSource delegate;
    private final Schema schema;

    public GorFileDataSource(Path path) {
        NativeSchemaInference.SchemaResult result = inferSchema(path);
        this.schema = result.schema();
        // The Path form reads bytes rather than going through a decoding BufferedReader.
        this.delegate = new TsvFileDataSource(path, schema, result.headerLines());
    }

    private static NativeSchemaInference.SchemaResult inferSchema(Path path) {
        try (BufferedReader r = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            return NativeSchemaInference.readSchema(r);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read header from " + path, e);
        }
    }

    /**
     * Restricts the scan to a range, which for a plain file means bisecting to its first row
     * rather than reading everything and discarding what falls outside.
     */
    @Override
    public boolean pushRange(String chrom, int start, int stop) {
        return delegate.pushRange(chrom, start, stop);
    }

    @Override
    public Schema schema() {
        return schema;
    }

    @Override
    public List<Partition> partitions() {
        return delegate.partitions();
    }
}
