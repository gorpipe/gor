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
    private final Path path;
    private final int headerLines;

    public GorFileDataSource(Path path) {
        NativeSchemaInference.SchemaResult result = inferSchema(path);
        this.schema = result.schema();
        this.typesDeclared = result.typesDeclared();
        this.path = path;
        this.headerLines = result.headerLines();
        // The Path form reads bytes rather than going through a decoding BufferedReader.
        this.delegate = new TsvFileDataSource(path, schema, result.headerLines());
    }

    /** The same file, its columns read as the given types. */
    @Override
    public DataSource withTypes(Schema typed) {
        return new GorFileDataSource(typed, new TsvFileDataSource(path, typed, headerLines), true,
                path, headerLines);
    }

    private GorFileDataSource(Schema schema, TsvFileDataSource delegate, boolean typesDeclared,
                              Path path, int headerLines) {
        this.schema = schema;
        this.delegate = delegate;
        this.typesDeclared = typesDeclared;
        this.path = path;
        this.headerLines = headerLines;
    }

    /** Declared when the file carries a ##types line. */
    @Override
    public boolean declaresTypes() {
        return typesDeclared;
    }

    /** Whether the file is a GOR file by its name, rather than a TSV file read through this. */
    private static boolean isGorFile(Path path) {
        return !path.getFileName().toString().toLowerCase(java.util.Locale.ROOT).endsWith(".tsv");
    }

    private static NativeSchemaInference.SchemaResult inferSchema(Path path) {
        try (BufferedReader r = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            return NativeSchemaInference.readSchema(r, isGorFile(path));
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
        return ranged == null ? null
                : new GorFileDataSource(schema, ranged, typesDeclared, path, headerLines);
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
