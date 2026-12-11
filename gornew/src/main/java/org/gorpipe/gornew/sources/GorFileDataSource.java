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
    /** Whether the column types were worked out from the rows, rather than read off the file. */
    private final boolean typesSettled;
    private final Path path;
    private final int headerLines;

    public GorFileDataSource(Path path) {
        NativeSchemaInference.SchemaResult result = inferSchema(path);
        this.schema = result.schema();
        // A ##types line is a hint: old gorpipe works the types of the columns a query reads as
        // numbers out from the rows whatever the line says, and so does gornew.
        this.typesSettled = false;
        this.path = path;
        this.headerLines = result.headerLines();
        // The Path form reads bytes rather than going through a decoding BufferedReader.
        this.delegate = new TsvFileDataSource(path, schema, result.headerLines());
    }

    /**
     * A file with no header, as old gorpipe's NOR reads one: its {@code columns} columns named
     * {@code col1}, {@code col2} and on, and its first line a row.
     */
    public static GorFileDataSource headerless(Path path, int columns) {
        List<org.gorpipe.gornew.api.Field> fields = new java.util.ArrayList<>(columns);
        for (int i = 1; i <= columns; i++) {
            fields.add(new org.gorpipe.gornew.api.Field("col" + i, org.gorpipe.gornew.api.DataType.STRING));
        }
        Schema schema = new Schema(fields, false);
        return new GorFileDataSource(schema, new TsvFileDataSource(path, schema, 0), false, path, 0);
    }

    /** The same file, its columns read as the given types. */
    @Override
    public DataSource withTypes(Schema typed) {
        return new GorFileDataSource(typed, new TsvFileDataSource(path, typed, headerLines), true,
                path, headerLines);
    }

    private GorFileDataSource(Schema schema, TsvFileDataSource delegate, boolean typesSettled,
                              Path path, int headerLines) {
        this.schema = schema;
        this.delegate = delegate;
        this.typesSettled = typesSettled;
        this.path = path;
        this.headerLines = headerLines;
    }

    /**
     * Declared once the types have been worked out from the rows, and not before, even when the
     * file carries a {@code ##types} line.
     *
     * Old gorpipe does not read that line as the columns' types: it works out the type of every
     * column a query reads as a number from the first rows, and a column the line calls an int
     * but which holds 1.5 is a double to it, one it calls text but which holds numbers is a
     * number. The line still gives the schema the file is read with until then, so a column no
     * step reads as a number is passed on, and written, with the type the line gave it.
     */
    @Override
    public boolean declaresTypes() {
        return typesSettled;
    }

    /**
     * Whether the file is a GOR file by its name, rather than a TSV, NOR or text file read through
     * this: only a GOR file's second column is its position whatever the header calls it.
     */
    private static boolean isGorFile(Path path) {
        return path.getFileName().toString().toLowerCase(java.util.Locale.ROOT).endsWith(".gor");
    }

    private static NativeSchemaInference.SchemaResult inferSchema(Path path) {
        // Read leniently: a byte that is not UTF-8 is U+FFFD, as old gorpipe reads it, not a failure.
        try (BufferedReader r = new BufferedReader(new java.io.InputStreamReader(Files.newInputStream(path),
                StandardCharsets.UTF_8))) {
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
                : new GorFileDataSource(schema, ranged, typesSettled, path, headerLines);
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
