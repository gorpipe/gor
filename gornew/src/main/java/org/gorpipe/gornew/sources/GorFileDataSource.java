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
    private final boolean typesDeclared;

    public GorFileDataSource(Path path) {
        NativeSchemaInference.SchemaResult result = inferSchema(path);
        this.schema = result.schema();
        this.typesDeclared = result.typesDeclared();
        // The Path form reads bytes rather than going through a decoding BufferedReader.
        this.delegate = new TsvFileDataSource(path, schema, result.headerLines());
    }

    private GorFileDataSource(Schema schema, TsvFileDataSource delegate, boolean typesDeclared) {
        this.schema = schema;
        this.delegate = delegate;
        this.typesDeclared = typesDeclared;
    }

    /** Declared when the file carries a ##types line. */
    @Override
    public boolean declaresTypes() {
        return typesDeclared;
    }

    private static NativeSchemaInference.SchemaResult inferSchema(Path path) {
        try (BufferedReader r = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            return NativeSchemaInference.readSchema(r);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read header from " + path, e);
        }
    }

    /**
     * A view restricted to a range, which for a plain file means bisecting to its first row
     * rather than reading everything and discarding what falls outside.
     */
    @Override
    public DataSource withRange(String chrom, int start, int stop) {
        TsvFileDataSource ranged = delegate.withRange(chrom, start, stop);
        return ranged == null ? null : new GorFileDataSource(schema, ranged, typesDeclared);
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
