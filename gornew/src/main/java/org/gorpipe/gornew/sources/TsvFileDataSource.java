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

    /**
     * How many data lines have been read, across every reader.
     *
     * Seeking to a range is invisible in the rows returned — the answer is the same either way —
     * so the count is exposed for a test to assert that a lookup really did skip most of the
     * file. It costs an increment per line.
     */
    private static final java.util.concurrent.atomic.LongAdder LINES_READ =
            new java.util.concurrent.atomic.LongAdder();
    private static final int READ_BUFFER = 1 << 16;

    /** Set when the source is a plain file, which is read as bytes. */
    private final Path file;
    /** Set on a view of this source made for a range; the scan then bisects to it. */
    private final String rangeChrom;
    private final int rangeStart;
    private final int rangeStop;
    private final Callable<BufferedReader> streamFactory;
    private final Schema schema;
    private final int headerLines;

    /** The file read, or null when the rows come from a stream. */
    public Path file() { return file; }

    public TsvFileDataSource(Path file, Schema schema) {
        this(file, schema, 1);
    }

    public TsvFileDataSource(Path file, Schema schema, int headerLines) {
        this(file, null, schema, headerLines, null, 0, 0);
    }

    public TsvFileDataSource(Callable<BufferedReader> streamFactory, Schema schema) {
        this(streamFactory, schema, 1);
    }

    public TsvFileDataSource(Callable<BufferedReader> streamFactory, Schema schema, int headerLines) {
        this(null, streamFactory, schema, headerLines, null, 0, 0);
    }

    private TsvFileDataSource(Path file, Callable<BufferedReader> streamFactory, Schema schema,
                              int headerLines, String rangeChrom, int rangeStart, int rangeStop) {
        this.file = file;
        this.streamFactory = streamFactory;
        this.schema = schema;
        this.headerLines = headerLines;
        this.rangeChrom = rangeChrom;
        this.rangeStart = rangeStart;
        this.rangeStop = rangeStop;
    }

    /** Data lines read so far. For tests that check a range really did seek past most of them. */
    public static long linesRead() {
        return LINES_READ.sum();
    }

    /** Zeroes the line counter, so a test can measure one query. */
    public static void resetLinesRead() {
        LINES_READ.reset();
    }

    /**
     * A view of this file restricted to a range, which here means bisecting to its first row.
     *
     * Only a real file can be bisected; a reader handed to us as a stream — the BGZF .gorz
     * delegate — cannot, so it declines and the caller filters rows instead.
     */
    TsvFileDataSource withRange(String chrom, int start, int stop) {
        if (file == null) return null;
        return new TsvFileDataSource(file, null, schema, headerLines, chrom, start, stop);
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
                return scan(projection, model, org.gorpipe.gornew.api.Batches.rows());
            }

            @Override
            public CloseableBatchIterator scan(List<String> projection, RowModel model, int batchRows) {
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
                    return new ByteIt(file, indexes, outSchema, headerLines, model, batchRows,
                            rangeChrom, rangeStart, rangeStop);
                }
                try {
                    return new It(streamFactory.call(), indexes, outSchema, headerLines, model, batchRows);
                } catch (IOException e) {
                    throw new UncheckedIOException("Failed to open TSV source", e);
                } catch (Exception e) {
                    throw new IllegalStateException("Failed to open TSV source", e);
                }
            }
        });
    }

    /** Whether {@code indexes} picks every one of {@code width} columns, in order. */
    static boolean isIdentity(int[] indexes, int width) {
        if (indexes.length != width) return false;
        for (int i = 0; i < width; i++) if (indexes[i] != i) return false;
        return true;
    }

    /** Reads a plain file as bytes, decoding a buffer at a time. */
    private final class ByteIt implements CloseableBatchIterator {
        private final Path path;
        private final int headerLines;
        private InputStream in;
        private BlockText.ByteLines lines;
        private final int[] indexes;
        private final Schema outSchema;
        private final RowModel model;
        private final int batchRows;
        /** Whether every source column is read, in order, so a line can go into a batch whole. */
        private final boolean wholeLine;
        private final int[] starts;
        private final int[] ends;
        /** The current line, as bytes of the reader's own buffer. */
        private byte[] line;
        private int lineFrom;
        private int lineLen;
        private int peekedLength = -2; // -2 nothing peeked, -1 end of input
        private boolean closed;

        /** The range to restrict to, or null for the whole file. */
        private final String rangeChrom;
        private final int rangeStart;
        private final int rangeStop;
        /** Whether the range's chromosome has been seen, so leaving it means the end. */
        private boolean insideChrom;
        /** The range's chromosome as bytes, to order rows against it. */
        private final byte[] rangeChromBytes;
        /** Set once the scan has passed the end of the range. */
        private boolean pastRange;

        ByteIt(Path path, int[] indexes, Schema outSchema, int headerLines, RowModel model,
               int batchRows, String rangeChrom, int rangeStart, int rangeStop) {
            this.path = path;
            this.batchRows = batchRows;
            this.wholeLine = isIdentity(indexes, schema.size());
            this.headerLines = headerLines;
            this.indexes = indexes;
            this.outSchema = outSchema;
            this.model = model;
            this.rangeChrom = rangeChrom;
            this.rangeStart = rangeStart;
            this.rangeStop = rangeStop;
            this.rangeChromBytes = rangeChrom == null ? null : rangeChrom.getBytes(StandardCharsets.UTF_8);
            this.starts = new int[schema.size()];
            this.ends = new int[schema.size()];
            open(rangeChrom == null ? 0 : seekOffset());
        }

        /** Where reading starts: the first line of the range, found by bisection. */
        private long seekOffset() {
            try (java.nio.channels.FileChannel channel =
                         java.nio.channels.FileChannel.open(path, java.nio.file.StandardOpenOption.READ)) {
                long afterHeader = headerEnd(channel);
                return LineSeek.firstAtOrAfter(channel, afterHeader, rangeChrom, rangeStart);
            } catch (IOException e) {
                throw new UncheckedIOException("Failed to seek in " + path, e);
            }
        }

        /** The offset just past the header lines, which bisection must not stray into. */
        private long headerEnd(java.nio.channels.FileChannel channel) throws IOException {
            java.nio.ByteBuffer buffer = java.nio.ByteBuffer.allocate(64 * 1024);
            long offset = 0;
            int seen = 0;
            while (seen < headerLines) {
                buffer.clear();
                int read = channel.read(buffer, offset);
                if (read <= 0) return offset;
                for (int i = 0; i < read; i++) {
                    if (buffer.get(i) == '\n') {
                        seen++;
                        if (seen == headerLines) return offset + i + 1;
                    }
                }
                offset += read;
            }
            return offset;
        }

        /** Opens the file at {@code offset}, skipping the header when starting from the top. */
        private void open(long offset) {
            try {
                java.nio.channels.FileChannel channel =
                        java.nio.channels.FileChannel.open(path, java.nio.file.StandardOpenOption.READ);
                channel.position(offset);
                this.in = java.nio.channels.Channels.newInputStream(channel);
            } catch (IOException e) {
                throw new UncheckedIOException("Failed to open " + path, e);
            }
            // Text: a line that is not UTF-8 is read as old gorpipe reads it, U+FFFD for what is not.
            this.lines = new BlockText.ByteLines(in, READ_BUFFER, true);
            if (offset == 0) {
                // Header lines were consumed externally for schema inference.
                for (int i = 0; i < headerLines; i++) {
                    if (lines.next() < 0) break;
                }
            }
        }

        private static final int BEFORE_RANGE = -1;
        private static final int IN_RANGE = 0;
        private static final int PAST_RANGE = 1;

        /**
         * Where the current row sits relative to the range.
         *
         * Rows are ordered, so a position past the end of the range means the rest of the
         * chromosome is too, and a chromosome that changes after the range's own has been seen
         * means the file is done.
         *
         * Before the range's chromosome is reached, a row of another one is passed over if its
         * chromosome sorts first, and ends the scan if it sorts after: the bisection lands where
         * the chromosome would be, in the text order old gorpipe's seek takes a file to be in, so
         * a later one there means the file has none. Without that, a PGOR partition for a
         * chromosome the file does not hold read on to the end of the file. The bisection may
         * land a line or two early, on the last rows of the chromosome before, which is why a row that
         * sorts first is passed over rather than taken to mean the same.
         */
        private int rowVerdict() {
            int from = starts[0];
            int to = ends[0];
            if (!sameChrom(from, to)) {
                if (insideChrom) return PAST_RANGE;
                return LineSeek.compareChrom(line, from, to, rangeChromBytes) > 0 ? PAST_RANGE : BEFORE_RANGE;
            }
            insideChrom = true;
            int pos = 0;
            for (int i = starts[1]; i < ends[1]; i++) {
                int digit = line[i] - '0';
                if (digit < 0 || digit > 9) break;
                pos = pos * 10 + digit;
            }
            if (pos > rangeStop) return PAST_RANGE;
            return pos < rangeStart ? BEFORE_RANGE : IN_RANGE;
        }

        private boolean sameChrom(int from, int to) {
            if (to - from != rangeChrom.length()) return false;
            for (int i = 0; i < rangeChrom.length(); i++) {
                if ((char) line[from + i] != rangeChrom.charAt(i)) return false;
            }
            return true;
        }

        /** Reads the next non-empty line into {@link #text}; false at end of input. */
        private boolean advance() {
            int len;
            do {
                len = lines.next();
            } while (len == 0);
            if (len < 0) return false;
            // Counted here and added to the shared total a batch at a time: a shared counter
            // touched for every line costs readers on several threads more than the count is worth.
            linesSinceFlush++;
            line = lines.buffer();
            lineFrom = lines.offset();
            lineLen = len;
            return true;
        }

        @Override
        public boolean hasNext() {
            if (closed || pastRange) return false;
            if (peekedLength == -2) peekedLength = advance() ? 1 : -1;
            return peekedLength > 0;
        }

        @Override
        public RecordBatch next() {
            if (!hasNext()) throw new NoSuchElementException();
            int ncols = indexes.length;
            try (RowModel.BatchBuilder builder = model.newBuilder(outSchema, batchRows)) {
                int n = 0;
                while (n < batchRows && hasNext()) {
                    peekedLength = -2; // consume the peeked line
                    int fields = BlockText.splitOffsets(line, lineFrom, lineLen, schema.size(),
                            starts, ends);
                    if (rangeChrom != null) {
                        int verdict = rowVerdict();
                        if (verdict == PAST_RANGE) {
                            pastRange = true;
                            break;
                        }
                        if (verdict == BEFORE_RANGE) continue;
                    }
                    // The whole line at once, where it is exactly the row: every column, in order,
                    // and nothing after the last one.
                    if (!(wholeLine && fields == ncols && ends[ncols - 1] == lineFrom + lineLen
                            && builder.appendLine(n, line, lineFrom, ends, 0))) {
                        for (int c = 0; c < ncols; c++) {
                            int f = indexes[c];
                            // Past the end of a ragged row: the column reads as null.
                            int from = f < fields ? starts[f] : 0;
                            int to = f < fields ? ends[f] : 0;
                            builder.setFromText(c, n, line, from, to);
                        }
                    }
                    n++;
                }
                flushLineCount();
                return builder.build(n);
            }
        }

        /** Lines read since the shared count was last brought up to date. */
        private long linesSinceFlush;

        private void flushLineCount() {
            if (linesSinceFlush > 0) {
                LINES_READ.add(linesSinceFlush);
                linesSinceFlush = 0;
            }
        }

        @Override
        public void close() {
            if (closed) return;
            closed = true;
            flushLineCount();
            closeStream();
        }

        private void closeStream() {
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
        private final int batchRows;
        // Reused across rows: field bounds rather than a String per field.
        private final int[] starts;
        private final int[] ends;
        private String peeked;
        private boolean closed;
        private int headersLeft;

        It(BufferedReader r, int[] indexes, Schema outSchema, int headerLines, RowModel model,
           int batchRows) {
            this.reader = r;
            this.batchRows = batchRows;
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
            try (RowModel.BatchBuilder builder = model.newBuilder(outSchema, batchRows)) {
                int n = 0;
                while (n < batchRows && peeked != null) {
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
