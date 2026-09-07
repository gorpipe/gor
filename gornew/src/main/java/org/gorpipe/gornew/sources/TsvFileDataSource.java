package org.gorpipe.gornew.sources;

import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.DataSource;
import org.gorpipe.gornew.api.Partition;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.RowModel;
import org.gorpipe.gornew.api.RowModels;
import org.gorpipe.gornew.api.Schema;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.concurrent.Callable;

public final class TsvFileDataSource implements DataSource {
    private static final int BATCH_SIZE = 1024;

    private final Callable<BufferedReader> streamFactory;
    private final Schema schema;
    private final int headerLines;

    public TsvFileDataSource(Path file, Schema schema) {
        this(() -> Files.newBufferedReader(file, StandardCharsets.UTF_8), schema, 1);
    }

    public TsvFileDataSource(Path file, Schema schema, int headerLines) {
        this(() -> Files.newBufferedReader(file, StandardCharsets.UTF_8), schema, headerLines);
    }

    public TsvFileDataSource(Callable<BufferedReader> streamFactory, Schema schema) {
        this(streamFactory, schema, 1);
    }

    public TsvFileDataSource(Callable<BufferedReader> streamFactory, Schema schema, int headerLines) {
        this.streamFactory = streamFactory;
        this.schema = schema;
        this.headerLines = headerLines;
    }

    @Override
    public Schema schema() {
        return schema;
    }

    @Override
    public List<Partition> partitions() {
        return List.of(new Partition() {
            @Override
            public Schema schema() {
                return schema;
            }

            @Override
            public CloseableBatchIterator scan(List<String> projection) {
                return scan(projection, RowModels.defaultModel());
            }

            @Override
            public CloseableBatchIterator scan(List<String> projection, RowModel model) {
                int[] indexes;
                Schema outSchema;
                if (projection.isEmpty()) {
                    indexes = new int[schema.size()];
                    for (int i = 0; i < indexes.length; i++) indexes[i] = i;
                    outSchema = schema;
                } else {
                    indexes = new int[projection.size()];
                    for (int i = 0; i < indexes.length; i++) indexes[i] = schema.indexOf(projection.get(i));
                    outSchema = schema.project(indexes);
                }
                try {
                    return new It(streamFactory.call(), indexes, outSchema, headerLines, model);
                } catch (IOException e) {
                    throw new UncheckedIOException("Failed to open TSV source", e);
                } catch (Exception e) {
                    throw new IllegalStateException("Failed to open TSV source", e);
                }
            }
        });
    }

    private final class It implements CloseableBatchIterator {
        private final BufferedReader reader;
        private final int[] indexes;
        private final Schema outSchema;
        private final RowModel model;
        // Reused across rows: field bounds rather than a String per field.
        private final int[] starts;
        private final int[] ends;
        private String peeked;
        private boolean closed;
        private int headersLeft;

        It(BufferedReader r, int[] indexes, Schema outSchema, int headerLines, RowModel model) {
            this.reader = r;
            this.indexes = indexes;
            this.outSchema = outSchema;
            this.headersLeft = headerLines;
            this.model = model;
            this.starts = new int[schema.size()];
            this.ends = new int[schema.size()];
        }

        private String readLine() {
            try {
                while (headersLeft > 0) {
                    // Discard header lines — they were consumed externally for schema inference.
                    reader.readLine();
                    headersLeft--;
                }
                // Blank lines carry no fields; skip them rather than emitting all-null rows.
                String line;
                do {
                    line = reader.readLine();
                } while (line != null && line.isEmpty());
                return line;
            } catch (Throwable e) {
                throw new IllegalStateException("Read failed, last line: " + peeked, e);
            }
        }

        @Override
        public boolean hasNext() {
            if (closed) return false;
            if (peeked == null) peeked = readLine();
            return peeked != null;
        }

        @Override
        public RecordBatch next() {
            if (!hasNext()) throw new NoSuchElementException();
            int ncols = indexes.length;
            try (RowModel.BatchBuilder builder = model.newBuilder(outSchema, BATCH_SIZE)) {
                int n = 0;
                while (n < BATCH_SIZE && peeked != null) {
                    String line = peeked;
                    peeked = readLine();
                    int fields = splitOffsets(line, schema.size(), starts, ends);
                    for (int c = 0; c < ncols; c++) {
                        int f = indexes[c];
                        // Past the end of a ragged row: the column reads as null.
                        int from = f < fields ? starts[f] : 0;
                        int to = f < fields ? ends[f] : 0;
                        builder.setFromText(c, n, line, from, to);
                    }
                    n++;
                }
                return builder.build(n);
            }
        }

        @Override
        public void close() {
            if (closed) return;
            closed = true;
            try { reader.close(); } catch (IOException ignored) {}
        }
    }

    /**
     * Records where each of the first {@code expected} fields of a tab-separated line begins and
     * ends, and returns how many it found.
     *
     * Bounds rather than substrings: a field the projection does not read is never materialized,
     * and an integer field is parsed where it lies. A ragged row simply yields fewer fields, which
     * the caller reads as nulls — it must not throw mid-scan.
     */
    static int splitOffsets(String line, int expected, int[] starts, int[] ends) {
        int from = 0;
        int len = line.length();
        int c = 0;
        while (c < expected && from <= len) {
            int to = line.indexOf('\t', from);
            if (to < 0) to = len;
            starts[c] = from;
            ends[c] = to;
            from = to + 1;
            c++;
        }
        return c;
    }
}
