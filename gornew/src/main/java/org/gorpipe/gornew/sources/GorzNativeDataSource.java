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
import org.gorpipe.gornew.api.SupportsRangePushdown;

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
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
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
public final class GorzNativeDataSource implements DataSource, SupportsRangePushdown {


    /** Bit 0 of a block's marker byte: the columns were encoded against an external lookup map. */
    private static final int COLUMN_ENCODED = 0x01;
    /** Bit 1: zstd rather than zlib. */
    private static final int ZSTD = 0x02;

    /**
     * How many blocks have been decompressed, across every reader.
     *
     * Skipping a block is the whole point of pushing a range down here, and nothing about the
     * rows returned reveals whether it happened — so the count is exposed for a test to assert
     * on. It costs an increment per block.
     */
    private static final java.util.concurrent.atomic.LongAdder BLOCKS_DECOMPRESSED =
            new java.util.concurrent.atomic.LongAdder();

    private final Path path;
    private final Schema schema;
    /** Where the blocks start, past the header line. */
    private final long blocksStart;
    /** Whether the column types were worked out rather than left as GORZ's text defaults. */
    private final boolean typesSettled;
    /** Set on a view made for a range; the scan then skips blocks that cannot hold a match. */
    private final String rangeChrom;
    private final int rangeStart;
    private final int rangeStop;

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
            this.schema = NativeSchemaInference.readSchema(r, true).schema();
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read GORZ header from " + path, e);
        }
        this.blocksStart = header.getBytes(StandardCharsets.UTF_8).length + 1L;
        this.typesSettled = false;
        this.rangeChrom = null;
        this.rangeStart = 0;
        this.rangeStop = 0;
    }

    private GorzNativeDataSource(Path path, Schema schema, long blocksStart, boolean typesSettled,
                                 String rangeChrom, int rangeStart, int rangeStop) {
        this.path = path;
        this.schema = schema;
        this.blocksStart = blocksStart;
        this.typesSettled = typesSettled;
        this.rangeChrom = rangeChrom;
        this.rangeStart = rangeStart;
        this.rangeStop = rangeStop;
    }

    /** A GORZ states no types; once they are worked out, they are this source's. */
    @Override
    public boolean declaresTypes() {
        return typesSettled;
    }

    /** The same file, its columns read as the given types. */
    @Override
    public DataSource withTypes(Schema typed) {
        return new GorzNativeDataSource(path, typed, blocksStart, true, rangeChrom, rangeStart, rangeStop);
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

    /** Blocks decompressed so far. For tests that check a range really did skip past blocks. */
    public static long blocksDecompressed() {
        return BLOCKS_DECOMPRESSED.sum();
    }

    /** Zeroes the block counter, so a test can measure one query. */
    public static void resetBlocksDecompressed() {
        BLOCKS_DECOMPRESSED.reset();
    }

    /**
     * A view restricted to a range, which for this format means skipping blocks.
     *
     * Every block is prefixed with the chromosome and position of its last row, in the clear, so
     * whether a block can hold a matching row is decided before a byte of it is decompressed —
     * and since the file is ordered by that key, the first block of a range is found by bisecting
     * on it rather than by walking the file. A lookup reads the blocks its range falls in and
     * nothing else.
     *
     * The caller still filters rows, so this only has to be conservative, never exact.
     */
    @Override
    public DataSource withRange(String chrom, int start, int stop) {
        return new GorzNativeDataSource(path, schema, blocksStart, typesSettled, chrom, start, stop);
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
                    for (int i = 0; i < indexes.length; i++) {
                        indexes[i] = schema.indexOf(projection.get(i));
                    }
                    outSchema = schema.project(indexes);
                }
                return new BlockIterator(path, schema.size(), indexes, outSchema, model, batchRows,
                        rangeChrom, rangeStart, rangeStop, blocksStart);
            }
        });
    }

    // -----------------------------------------------------------------------

    private static final class BlockIterator implements CloseableBatchIterator {

        private final InputStream in;
        private final BlockText.ByteLines lines;
        private final int sourceColumns;
        private final int[] indexes;
        private final Schema outSchema;
        private final RowModel model;
        private final int batchRows;
        /** Whether every source column is read, in order, so a line can go into a batch whole. */
        private final boolean wholeLine;
        private final Unzipper unzipper = new Unzipper();

        /** Decompressed block text, reused and grown as blocks demand. */
        private byte[] plain = new byte[64 * 1024];
        /**
         * How much of {@link #plain} the current block fills. Rows are read straight out of it:
         * both row models store text as UTF-8, so decoding the block to characters only to encode
         * each field back again would be a round trip that changes nothing.
         */
        private int byteCount;
        private int cursor;

        /**
         * Blocks waiting to be parsed, already decompressed.
         *
         * Inflating a block and parsing its rows are the two halves of reading this format, and
         * done one after the other they add up: a wide scan spent as long inflating as the whole
         * plain-text scan takes. The halves are independent — a block decompresses without
         * knowing anything about the rows of the one before it — so inflating runs a block or two
         * ahead on a thread of its own and the two halves overlap instead.
         */
        private final BlockingQueue<Object> ready = new ArrayBlockingQueue<>(2);
        /** Decompressed buffers the parser has finished with, for the inflater to fill again. */
        private final BlockingQueue<byte[]> spare = new ArrayBlockingQueue<>(4);
        private Thread inflaterThread;
        private volatile boolean stopping;

        private final int[] starts;
        private final int[] ends;
        private boolean typeKnown;
        private boolean exhausted;
        private boolean closed;

        /** The range to restrict to, as bytes, or null for the whole file. */
        private final byte[] rangeChrom;
        private final int rangeStart;
        private final int rangeStop;
        /** Whether the range's chromosome has been reached, so leaving it means the end. */
        private boolean insideChrom;
        /** Set when the block being read is the last one that can hold a matching row. */
        private boolean lastInRange;

        BlockIterator(Path path, int sourceColumns, int[] indexes, Schema outSchema, RowModel model,
                      int batchRows, String rangeChrom, int rangeStart, int rangeStop,
                      long blocksStart) {
            this.batchRows = batchRows;
            this.wholeLine = TsvFileDataSource.isIdentity(indexes, sourceColumns);
            this.rangeChrom = rangeChrom == null ? null
                    : rangeChrom.getBytes(StandardCharsets.UTF_8);
            this.rangeStart = rangeStart;
            this.rangeStop = rangeStop;
            this.sourceColumns = sourceColumns;
            this.indexes = indexes;
            this.outSchema = outSchema;
            this.model = model;
            this.starts = new int[sourceColumns];
            this.ends = new int[sourceColumns];
            long from = blocksStart;
            if (rangeChrom != null) {
                // The block keys are ordered, so the first block that can hold a row of the range
                // is found by bisection — the blocks before it are never even read.
                try (java.nio.channels.FileChannel channel = java.nio.channels.FileChannel.open(
                        path, java.nio.file.StandardOpenOption.READ)) {
                    from = LineSeek.firstAtOrAfter(channel, blocksStart, rangeChrom, rangeStart);
                } catch (IOException e) {
                    throw new UncheckedIOException("Failed to seek in " + path, e);
                }
            }
            try {
                java.nio.channels.FileChannel channel = java.nio.channels.FileChannel.open(
                        path, java.nio.file.StandardOpenOption.READ);
                channel.position(from);
                this.in = java.nio.channels.Channels.newInputStream(channel);
            } catch (IOException e) {
                throw new UncheckedIOException("Failed to open " + path, e);
            }
            // Reading starts past the header either way, so there is no line to discard here.
            this.lines = new BlockText.ByteLines(in, 1 << 16);
        }

        @Override
        public boolean hasNext() {
            if (closed) return false;
            while (cursor >= byteCount) {
                if (!loadBlock()) return false;
            }
            return true;
        }

        @Override
        public RecordBatch next() {
            if (!hasNext()) throw new NoSuchElementException();
            int ncols = indexes.length;
            try (RowModel.BatchBuilder builder = model.newBuilder(outSchema, batchRows)) {
                int n = 0;
                while (n < batchRows && hasNext()) {
                    int from = cursor;
                    int to = lineEnd(from);
                    cursor = to + 1;
                    if (to == from) continue; // blank line between blocks carries no fields
                    int fields = BlockText.splitOffsets(plain, from, to - from, sourceColumns,
                            starts, ends);
                    // The whole line at once, where it is exactly the row.
                    if (!(wholeLine && fields == ncols && ends[ncols - 1] == to
                            && builder.appendLine(n, plain, from, ends, 0))) {
                        for (int c = 0; c < ncols; c++) {
                            int f = indexes[c];
                            // Past the end of a ragged row: the column reads as null.
                            int start = f < fields ? starts[f] : 0;
                            int end = f < fields ? ends[f] : 0;
                            builder.setFromText(c, n, plain, start, end);
                        }
                    }
                    n++;
                }
                return builder.build(n);
            }
        }

        private int lineEnd(int from) {
            int i = from;
            while (i < byteCount && plain[i] != '\n') i++;
            return i;
        }

        /** A block's decompressed bytes, on their way from the inflater to the parser. */
        private record Inflated(byte[] data, int length) {}

        /** Terminal marker: no more blocks. */
        private static final Object END = new Object();

        private record Failed(RuntimeException cause) {}

        /**
         * Makes the next block's rows available. False when there are none left.
         *
         * The first block is inflated on the caller's thread and starts the inflater afterwards,
         * so a lookup that reads one block and stops — which is what a range query over a large
         * file does — never starts a thread or reads ahead of itself.
         */
        private boolean loadBlock() {
            if (exhausted) return false;
            if (inflaterThread == null) {
                boolean any = inflateNext();
                if (!any) return false;
                startInflater();
                return true;
            }
            Object next;
            try {
                next = ready.take();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                exhausted = true;
                return false;
            }
            if (next == END) {
                exhausted = true;
                return false;
            }
            if (next instanceof Failed f) {
                exhausted = true;
                throw f.cause();
            }
            Inflated block = (Inflated) next;
            // The buffer just finished with goes back for the inflater to fill again.
            spare.offer(plain);
            plain = block.data();
            byteCount = block.length();
            cursor = 0;
            return true;
        }

        private void startInflater() {
            inflaterThread = new Thread(this::inflateAhead, "gornew-gorz-inflate");
            inflaterThread.setDaemon(true);
            inflaterThread.start();
        }

        /**
         * Inflates blocks until the file, the range, or the reader runs out.
         *
         * Handing a block over waits for the parser to have room, which is what keeps the reader
         * from running away with the file; a closed iterator is noticed between attempts rather
         * than by interrupting, since an interrupt in the middle of a read leaves the stream in
         * no state to be closed cleanly.
         */
        private void inflateAhead() {
            Object terminal = END;
            try {
                while (!stopping) {
                    byte[] into = spare.poll();
                    if (into == null) into = new byte[64 * 1024];
                    int len = inflateNextInto(into);
                    if (len == NO_BLOCK) continue;
                    if (len == NO_MORE) break;
                    if (!handOver(new Inflated(inflated, len))) return;
                    if (lastInRange) break;
                }
            } catch (RuntimeException e) {
                terminal = new Failed(e);
            }
            handOver(terminal);
        }

        /** Offers to the parser, giving up if the iterator is closed while we wait. */
        private boolean handOver(Object item) {
            try {
                while (!stopping) {
                    if (ready.offer(item, 50, java.util.concurrent.TimeUnit.MILLISECONDS)) return true;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return false;
        }

        private static final int NO_BLOCK = -1;
        private static final int NO_MORE = -2;

        /** Where {@link #inflateNextInto} left the block it inflated. */
        private byte[] inflated;

        /**
         * Reads one block line and inflates it, reusing {@code into} when it is big enough.
         *
         * Returns the decompressed length, {@link #NO_BLOCK} for a line that is not a block — a
         * stray blank one must not end the scan — or {@link #NO_MORE} at the end of the file or
         * the range.
         */
        private int inflateNextInto(byte[] into) {
            int len = lines.next();
            if (len < 0) return NO_MORE;
            byte[] buf = lines.buffer();
            int off = lines.offset();
            int payload = payloadStart(buf, off, len);
            if (payload < 0) return NO_BLOCK;
            if (rangeChrom != null) {
                int verdict = blockVerdict(buf, off, len);
                if (verdict == PAST_RANGE) return NO_MORE;
                // A block whose last row is before the range starts is not decompressed at all.
                if (verdict == BEFORE_RANGE) return NO_BLOCK;
            }
            if (!typeKnown) {
                unzipper.setType((buf[payload - 1] & ZSTD) == 0 ? CompressionType.ZLIB : CompressionType.ZSTD);
                typeKnown = true;
            }
            inflated = into;
            int n = unzipInto(buf, payload, off + len - payload);
            // A block's rows are text: what is not UTF-8 is read as old gorpipe reads it, U+FFFD.
            byte[] text = BlockText.wellFormedBlock(inflated, n);
            if (text != inflated) {
                inflated = text;
                n = text.length;
            }
            return n;
        }

        /** The first block, inflated on the caller's thread straight into the parser's buffer. */
        private boolean inflateNext() {
            while (true) {
                int len = inflateNextInto(plain);
                if (len == NO_MORE) {
                    exhausted = true;
                    return false;
                }
                if (len == NO_BLOCK) continue;
                plain = inflated;
                byteCount = len;
                cursor = 0;
                if (lastInRange) exhausted = true;
                return true;
            }
        }

        private static final int BEFORE_RANGE = -1;
        private static final int IN_RANGE = 0;
        private static final int PAST_RANGE = 1;

        /**
         * Decides what to do with a block from its key, without decompressing it.
         *
         * The key is the chromosome and position of the block's <em>last</em> row, so a key below
         * the range means every row in the block is too, and a key above the range's end means
         * the blocks after this one are as well — this one still has to be read, since its
         * earlier rows may fall inside.
         *
         * Chromosomes are compared by name only for equality, never for order: the file's
         * chromosome order is its own, so leaving the range's chromosome is recognised by having
         * been in it, not by deciding which name sorts first.
         */
        private int blockVerdict(byte[] buf, int off, int len) {
            int end = off + len;
            int chromEnd = off;
            while (chromEnd < end && buf[chromEnd] != '\t') chromEnd++;
            if (!sameChrom(buf, off, chromEnd)) {
                return insideChrom ? PAST_RANGE : BEFORE_RANGE;
            }
            insideChrom = true;
            int pos = 0;
            for (int i = chromEnd + 1; i < end && buf[i] != '\t'; i++) {
                int digit = buf[i] - '0';
                if (digit < 0 || digit > 9) break;
                pos = pos * 10 + digit;
            }
            if (pos < rangeStart) return BEFORE_RANGE;
            // Read this one, and stop after it if its last row is already past the range.
            lastInRange = pos > rangeStop;
            return IN_RANGE;
        }

        private boolean sameChrom(byte[] buf, int from, int to) {
            if (to - from != rangeChrom.length) return false;
            for (int i = 0; i < rangeChrom.length; i++) {
                if (buf[from + i] != rangeChrom[i]) return false;
            }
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

        /** Inflates into {@link #inflated}, growing it as the block demands. */
        private int unzipInto(byte[] buf, int from, int len) {
            BLOCKS_DECOMPRESSED.increment();
            // setInput converts the seven-bit payload back to eight bits in place, which is why the
            // line buffer is ours to scribble on.
            unzipper.setInput(buf, from, len);
            int total = 0;
            try {
                while (true) {
                    int read;
                    while ((read = unzipper.decompress(inflated, total, inflated.length - total)) > 0) {
                        total += read;
                    }
                    if (total == inflated.length) {
                        inflated = Arrays.copyOf(inflated, inflated.length * 2);
                    } else {
                        return total;
                    }
                }
            } catch (DataFormatException | IOException e) {
                throw new IllegalStateException("Corrupt GORZ block", e);
            }
        }

        @Override
        public void close() {
            if (closed) return;
            closed = true;
            // The inflater is told to stop and given a moment to leave the stream alone, since it
            // is the one reading from it. Whatever it has already inflated is plain bytes and
            // needs no closing of its own.
            stopping = true;
            ready.clear();
            if (inflaterThread != null) {
                try {
                    inflaterThread.join(java.util.concurrent.TimeUnit.SECONDS.toMillis(5));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            try {
                in.close();
            } catch (IOException ignored) {
                // Nothing useful to do while unwinding a scan.
            }
        }
    }

}
