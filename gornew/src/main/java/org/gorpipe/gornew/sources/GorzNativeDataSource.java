package org.gorpipe.gornew.sources;

import org.gorpipe.gor.binsearch.CompressionType;
import org.gorpipe.gor.binsearch.Unzipper;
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
import java.io.StringReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.zip.DataFormatException;

/**
 * Native reader for GORZ files in the format old gorpipe writes.
 *
 * <h2>Why this exists</h2>
 * {@link GorzFileDataSource} only reads a .gorz that is BGZF, which is what gornew used to emit.
 * Real GORZ — what old gorpipe writes, and what gornew's own WRITE now produces — went through the
 * old-engine adapter instead, which builds a {@code Row} object per row and then converts each one
 * into a batch. On the benchmark corpus that path cost up to five times the allocation of reading
 * the same data as plain text, and it was the single worst path in the engine.
 *
 * <h2>The format</h2>
 * A header line, then one line per compressed block:
 * <pre>chrom TAB pos TAB &lt;marker byte&gt;&lt;payload&gt; NEWLINE</pre>
 * The payload is deflate or zstd output re-encoded seven bits to the byte, so it can never contain
 * a newline and a block is always exactly one line. Bit 1 of the marker selects zstd over zlib;
 * bit 0 says the columns inside were encoded against a lookup table written after the header,
 * which this reader does not implement — {@link #isReadable} returns false for such a file and the
 * adapter takes it, as it did before.
 *
 * <h2>What it avoids</h2>
 * A block decompresses to plain text, which is decoded once per block and then parsed in place:
 * fields are located by offset and handed to the row model's builder, so a column the projection
 * does not want is never touched and an integer never becomes a String. No {@code Row} objects and
 * no per-field allocation.
 *
 * Blocks are keyed but not indexed here, so the whole file is one sequential partition — the same
 * as a .gorz with no .gori companion.
 */
public final class GorzNativeDataSource implements DataSource {

    private static final int BATCH_SIZE = 1024;

    /** Bit 0 of a block's marker byte: the columns were encoded against an external lookup map. */
    private static final int COLUMN_ENCODED = 0x01;
    /** Bit 1: zstd rather than zlib. */
    private static final int ZSTD = 0x02;

    private final Path path;
    private final Schema schema;

    public GorzNativeDataSource(Path path) {
        this.path = path;
        String header = readHeaderLine(path);
        if (header == null) {
            throw new IllegalStateException("Not a GORZ file this reader understands: " + path);
        }
        // A GORZ header is one tab-separated line with no '#' and no ##types pragma — the format
        // carries no type information, so every column but Pos reads back as text, exactly as it
        // does in the old engine.
        try (BufferedReader r = new BufferedReader(new StringReader(header))) {
            this.schema = NativeSchemaInference.readSchema(r).schema();
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read GORZ header from " + path, e);
        }
    }

    /**
     * True when this reader can read the file: a GORZ header, and a first block that is not
     * column-encoded.
     *
     * Checked by sniffing rather than by trusting the extension, because .gorz covers both this
     * format and the BGZF one gornew used to write.
     */
    public static boolean isReadable(Path path) {
        String header = readHeaderLine(path);
        if (header == null || header.isEmpty()) return false;
        Integer marker = readFirstMarker(path, header);
        // A file with a header and no blocks holds no rows, which this reader handles fine.
        return marker == null || (marker & COLUMN_ENCODED) == 0;
    }

    /**
     * The header line, or null when the file is not plain GORZ.
     *
     * A zero byte before the newline means an external column map follows the header, which only
     * appears with column encoding and which this reader does not read.
     */
    private static String readHeaderLine(Path path) {
        try (InputStream in = Files.newInputStream(path)) {
            byte[] buf = new byte[64 * 1024];
            int n = 0;
            int b;
            while ((b = in.read()) >= 0) {
                if (b == '\n') break;
                if (b == 0) return null;
                if (n == buf.length) return null; // absurdly long header: not our format
                buf[n++] = (byte) b;
            }
            if (b < 0 && n == 0) return null;
            String header = new String(buf, 0, n, StandardCharsets.UTF_8);
            // BGZF and other binary formats do not have a text header of column names.
            return header.indexOf('\t') < 0 && header.isBlank() ? null : header;
        } catch (IOException e) {
            return null;
        }
    }

    /** The marker byte of the first block, or null when the file has none. */
    private static Integer readFirstMarker(Path path, String header) {
        try (InputStream in = Files.newInputStream(path)) {
            long skip = header.getBytes(StandardCharsets.UTF_8).length + 1L;
            if (in.skip(skip) != skip) return null;
            int tabs = 0;
            int b;
            while ((b = in.read()) >= 0) {
                if (b == '\n') return null; // a block line must have its two key fields
                if (b == '\t' && ++tabs == 2) {
                    int marker = in.read();
                    return marker < 0 ? null : marker;
                }
            }
            return null;
        } catch (IOException e) {
            return null;
        }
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
                    for (int i = 0; i < indexes.length; i++) {
                        indexes[i] = schema.indexOf(projection.get(i));
                    }
                    outSchema = schema.project(indexes);
                }
                return new BlockIterator(path, schema.size(), indexes, outSchema, model);
            }
        });
    }

    // -----------------------------------------------------------------------

    private static final class BlockIterator implements CloseableBatchIterator {

        private final InputStream in;
        private final ByteLines lines;
        private final int sourceColumns;
        private final int[] indexes;
        private final Schema outSchema;
        private final RowModel model;
        private final Unzipper unzipper = new Unzipper();

        /** Decompressed block text, and its decoded form. Both grow and are reused. */
        private byte[] plain = new byte[64 * 1024];
        private char[] chars = new char[64 * 1024];
        private final CharArray text = new CharArray();
        private int charCount;
        private int cursor;

        private final int[] starts;
        private final int[] ends;
        private boolean typeKnown;
        private boolean exhausted;
        private boolean closed;

        BlockIterator(Path path, int sourceColumns, int[] indexes, Schema outSchema, RowModel model) {
            this.sourceColumns = sourceColumns;
            this.indexes = indexes;
            this.outSchema = outSchema;
            this.model = model;
            this.starts = new int[sourceColumns];
            this.ends = new int[sourceColumns];
            try {
                this.in = Files.newInputStream(path);
            } catch (IOException e) {
                throw new UncheckedIOException("Failed to open " + path, e);
            }
            this.lines = new ByteLines(in);
            // The header line is consumed by the schema read; skip past it here.
            if (lines.next() < 0) exhausted = true;
        }

        @Override
        public boolean hasNext() {
            if (closed) return false;
            while (cursor >= charCount) {
                if (!loadBlock()) return false;
            }
            return true;
        }

        @Override
        public RecordBatch next() {
            if (!hasNext()) throw new NoSuchElementException();
            int ncols = indexes.length;
            try (RowModel.BatchBuilder builder = model.newBuilder(outSchema, BATCH_SIZE)) {
                int n = 0;
                while (n < BATCH_SIZE && hasNext()) {
                    int from = cursor;
                    int to = lineEnd(from);
                    cursor = to + 1;
                    if (to == from) continue; // blank line between blocks carries no fields
                    text.set(chars, from, to);
                    int fields = splitOffsets(text, sourceColumns, starts, ends);
                    for (int c = 0; c < ncols; c++) {
                        int f = indexes[c];
                        // Past the end of a ragged row: the column reads as null.
                        int start = f < fields ? starts[f] : 0;
                        int end = f < fields ? ends[f] : 0;
                        builder.setFromText(c, n, text, start, end);
                    }
                    n++;
                }
                return builder.build(n);
            }
        }

        private int lineEnd(int from) {
            int i = from;
            while (i < charCount && chars[i] != '\n') i++;
            return i;
        }

        /** Reads and decompresses the next block. False at end of file. */
        private boolean loadBlock() {
            if (exhausted) return false;
            int len = lines.next();
            if (len < 0) {
                exhausted = true;
                return false;
            }
            byte[] buf = lines.buffer();
            int off = lines.offset();
            int payload = payloadStart(buf, off, len);
            if (payload < 0) {
                // Not a block line. Skipping it keeps a stray blank line from ending the scan.
                return true;
            }
            if (!typeKnown) {
                unzipper.setType((buf[payload - 1] & ZSTD) == 0 ? CompressionType.ZLIB : CompressionType.ZSTD);
                typeKnown = true;
            }
            int plainLen = unzip(buf, payload, off + len - payload);
            charCount = decode(plain, plainLen);
            cursor = 0;
            return true;
        }

        /**
         * Where the compressed payload begins: past the chrom and pos key fields and the marker
         * byte. Returns -1 when the line does not have the two key fields.
         */
        private static int payloadStart(byte[] buf, int off, int len) {
            int end = off + len;
            int i = off;
            int tabs = 0;
            while (i < end) {
                if (buf[i++] == '\t' && ++tabs == 2) return i + 1;
            }
            return -1;
        }

        private int unzip(byte[] buf, int from, int len) {
            // setInput converts the seven-bit payload back to eight bits in place, which is why the
            // line buffer is ours to scribble on.
            unzipper.setInput(buf, from, len);
            int total = 0;
            try {
                while (true) {
                    int read;
                    while ((read = unzipper.decompress(plain, total, plain.length - total)) > 0) {
                        total += read;
                    }
                    if (total == plain.length) {
                        plain = Arrays.copyOf(plain, plain.length * 2);
                    } else {
                        return total;
                    }
                }
            } catch (DataFormatException | IOException e) {
                throw new IllegalStateException("Corrupt GORZ block", e);
            }
        }

        /**
         * Decodes a decompressed block into characters, once per block.
         *
         * Genomic text is ASCII, so the common case widens bytes directly. A block with anything
         * else goes through the UTF-8 decoder, which is the only way to get the character offsets
         * the field splitting works in.
         */
        private int decode(byte[] src, int len) {
            if (chars.length < len) chars = new char[Integer.highestOneBit(len) * 2];
            int i = 0;
            for (; i < len; i++) {
                byte b = src[i];
                if (b < 0) break;
                chars[i] = (char) b;
            }
            if (i == len) return len;
            String decoded = new String(src, 0, len, StandardCharsets.UTF_8);
            if (chars.length < decoded.length()) {
                chars = new char[Integer.highestOneBit(decoded.length()) * 2];
            }
            decoded.getChars(0, decoded.length(), chars, 0);
            return decoded.length();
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

    /**
     * Hands out newline-terminated lines as slices of its own buffer.
     *
     * A block line is tens of kilobytes of payload, so reading it a byte at a time is measurable
     * and copying it out again is wasted: the caller gets offsets into the buffer, and the
     * decompressor is allowed to rewrite that region in place.
     */
    private static final class ByteLines {

        private final InputStream in;
        private byte[] buf = new byte[1 << 16];
        private int pos;
        private int limit;
        private int lineStart;
        private boolean eof;

        ByteLines(InputStream in) {
            this.in = in;
        }

        byte[] buffer() {
            return buf;
        }

        int offset() {
            return lineStart;
        }

        /** The length of the next line, or -1 at end of input. */
        int next() {
            while (true) {
                for (int i = pos; i < limit; i++) {
                    if (buf[i] == '\n') {
                        lineStart = pos;
                        int len = i - pos;
                        pos = i + 1;
                        return len;
                    }
                }
                if (eof) {
                    if (pos >= limit) return -1;
                    lineStart = pos;
                    int len = limit - pos;
                    pos = limit;
                    return len;
                }
                fill();
            }
        }

        private void fill() {
            if (pos > 0) {
                System.arraycopy(buf, pos, buf, 0, limit - pos);
                limit -= pos;
                pos = 0;
            }
            if (limit == buf.length) {
                buf = Arrays.copyOf(buf, buf.length * 2);
            }
            try {
                int read = in.read(buf, limit, buf.length - limit);
                if (read < 0) eof = true;
                else limit += read;
            } catch (IOException e) {
                throw new UncheckedIOException("Failed to read GORZ block", e);
            }
        }
    }

    /** A reusable window onto a char array, so a row can be parsed without being materialized. */
    private static final class CharArray implements CharSequence {

        private char[] array = new char[0];
        private int from;
        private int to;

        void set(char[] array, int from, int to) {
            this.array = array;
            this.from = from;
            this.to = to;
        }

        @Override
        public int length() {
            return to - from;
        }

        @Override
        public char charAt(int index) {
            return array[from + index];
        }

        @Override
        public CharSequence subSequence(int start, int end) {
            return new String(array, from + start, end - start);
        }

        @Override
        public String toString() {
            return new String(array, from, to - from);
        }
    }

    /**
     * Records where each of the first {@code expected} fields begins and ends, the same contract as
     * {@link TsvFileDataSource}'s but over a {@link CharSequence}, since a block's rows are a
     * window onto a decoded buffer rather than Strings.
     */
    static int splitOffsets(CharSequence line, int expected, int[] starts, int[] ends) {
        int len = line.length();
        int from = 0;
        int c = 0;
        while (c < expected && from <= len) {
            int to = from;
            while (to < len && line.charAt(to) != '\t') to++;
            starts[c] = from;
            ends[c] = to;
            from = to + 1;
            c++;
        }
        return c;
    }
}
