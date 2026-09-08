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
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.concurrent.Callable;

/**
 * Reader for tab-separated text.
 *
 * A file is read as bytes: {@code Files.newBufferedReader} runs every byte through a UTF-8 decoder
 * and hands back a String per line, so a scan paid a decode and an allocation per row before any
 * field was looked at. {@link BlockText} decodes a whole buffer in one pass instead — widening
 * directly when it is ASCII, which genomic text is — and rows are parsed as windows onto it.
 *
 * The {@code Callable<BufferedReader>} form remains for the callers whose bytes are not a plain
 * file: the BGZF .gorz delegate hands over a decompressing reader.
 */
public final class TsvFileDataSource implements DataSource {
    private static final int BATCH_SIZE = 1024;
    private static final int READ_BUFFER = 1 << 16;

    /** Set when the source is a plain file, which is read as bytes. */
    private final Path file;
    private final Callable<BufferedReader> streamFactory;
    private final Schema schema;
    private final int headerLines;

    public TsvFileDataSource(Path file, Schema schema) {
        this(file, schema, 1);
    }

    public TsvFileDataSource(Path file, Schema schema, int headerLines) {
        this.file = file;
        this.streamFactory = null;
        this.schema = schema;
        this.headerLines = headerLines;
    }

    public TsvFileDataSource(Callable<BufferedReader> streamFactory, Schema schema) {
        this(streamFactory, schema, 1);
    }

    public TsvFileDataSource(Callable<BufferedReader> streamFactory, Schema schema, int headerLines) {
        this.file = null;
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
                if (file != null) {
                    return new ByteIt(file, indexes, outSchema, headerLines, model);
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

    /** Reads a plain file as bytes, decoding a buffer at a time. */
    private final class ByteIt implements CloseableBatchIterator {
        private final InputStream in;
        private final BlockText.ByteLines lines;
        private final int[] indexes;
        private final Schema outSchema;
        private final RowModel model;
        private final int[] starts;
        private final int[] ends;
        private final org.gorpipe.gornew.api.CharWindow text = new org.gorpipe.gornew.api.CharWindow();
        private final int[] decodedLength = new int[1];
        private final BlockText.Utf8Decoder decoder = new BlockText.Utf8Decoder();
        private char[] chars = new char[256];
        private int peekedLength = -2; // -2 nothing peeked, -1 end of input
        private boolean closed;

        ByteIt(Path path, int[] indexes, Schema outSchema, int headerLines, RowModel model) {
            this.indexes = indexes;
            this.outSchema = outSchema;
            this.model = model;
            this.starts = new int[schema.size()];
            this.ends = new int[schema.size()];
            try {
                this.in = Files.newInputStream(path);
            } catch (IOException e) {
                throw new UncheckedIOException("Failed to open " + path, e);
            }
            this.lines = new BlockText.ByteLines(in, READ_BUFFER);
            // Header lines were consumed externally for schema inference.
            for (int i = 0; i < headerLines; i++) {
                if (lines.next() < 0) break;
            }
        }

        /** Reads the next non-empty line into {@link #text}; false at end of input. */
        private boolean advance() {
            int len;
            do {
                len = lines.next();
            } while (len == 0);
            if (len < 0) return false;
            chars = decoder.decode(lines.buffer(), lines.offset(), len, chars, decodedLength);
            text.set(chars, 0, decodedLength[0]);
            return true;
        }

        @Override
        public boolean hasNext() {
            if (closed) return false;
            if (peekedLength == -2) peekedLength = advance() ? 1 : -1;
            return peekedLength > 0;
        }

        @Override
        public RecordBatch next() {
            if (!hasNext()) throw new NoSuchElementException();
            int ncols = indexes.length;
            try (RowModel.BatchBuilder builder = model.newBuilder(outSchema, BATCH_SIZE)) {
                int n = 0;
                while (n < BATCH_SIZE && hasNext()) {
                    peekedLength = -2; // consume the peeked line
                    int fields = BlockText.splitOffsets(text, schema.size(), starts, ends);
                    for (int c = 0; c < ncols; c++) {
                        int f = indexes[c];
                        // Past the end of a ragged row: the column reads as null.
                        int from = f < fields ? starts[f] : 0;
                        int to = f < fields ? ends[f] : 0;
                        builder.setFromText(c, n, text, from, to);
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
            try {
                in.close();
            } catch (IOException ignored) {
                // Nothing useful to do while unwinding a scan.
            }
        }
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
