package org.gorpipe.gornew.arrow;

import org.apache.arrow.memory.ArrowBuf;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.BitVector;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.Float8Vector;
import org.apache.arrow.vector.IntVector;
import org.apache.arrow.vector.VarCharVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.ipc.ArrowFileReader;
import org.apache.arrow.vector.util.TransferPair;
import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.DataSource;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.Partition;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.RowModel;
import org.gorpipe.gornew.api.RowModels;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.api.SupportsRangePushdown;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;

/**
 * Native reader for Arrow IPC files (the format also known as Feather v2).
 *
 * The file's own record batches are the engine's batches: under the Arrow row model each column is
 * handed over with {@link TransferPair}, which moves ownership of the buffer to the query's
 * allocator without touching a byte of the data. That is the one path through gornew where reading
 * a file costs no copy and no parse at all — which is the point of having the format at all, and
 * what makes it the baseline the text readers are measured against.
 *
 * Under any other model the values are copied out into that model's builder, column by column
 * with the type switch hoisted out of the row loop.
 *
 * The whole file is one partition. Arrow IPC has a batch index but no genomic index, so there is
 * no equivalent of the .gori seek that lets .gorz split by chromosome; a query that wants
 * parallelism over Arrow input should partition over several files.
 */
public final class ArrowFileDataSource implements DataSource, SupportsRangePushdown {

    private static final byte[] MAGIC = "ARROW1".getBytes(StandardCharsets.US_ASCII);

    /**
     * How many record batches have been loaded, across every reader.
     *
     * Skipping a batch leaves no trace in the rows returned, so the count is exposed for a test
     * to assert that a range really did skip them.
     */
    private static final java.util.concurrent.atomic.LongAdder BATCHES_LOADED =
            new java.util.concurrent.atomic.LongAdder();

    /**
     * How many rows have been copied out of Arrow into another row model, across every reader.
     * A range should copy only the rows it covers, not the whole of every batch it touches.
     */
    private static final java.util.concurrent.atomic.LongAdder ROWS_CONVERTED =
            new java.util.concurrent.atomic.LongAdder();

    private final Path path;
    private final Schema schema;
    /** Set on a view made for a range; batches outside it are then never read. */
    private final String rangeChrom;
    private final int rangeStart;
    private final int rangeStop;

    public ArrowFileDataSource(Path path) {
        this.path = path;
        try (BufferAllocator allocator = ArrowMemory.newRoot();
             FileChannel channel = FileChannel.open(path, StandardOpenOption.READ);
             ArrowFileReader reader = new ArrowFileReader(channel, allocator)) {
            this.schema = ArrowSchemas.toGornew(reader.getVectorSchemaRoot().getSchema());
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read Arrow schema from " + path, e);
        }
        this.rangeChrom = null;
        this.rangeStart = 0;
        this.rangeStop = 0;
    }

    private ArrowFileDataSource(Path path, Schema schema,
                                String rangeChrom, int rangeStart, int rangeStop) {
        this.path = path;
        this.schema = schema;
        this.rangeChrom = rangeChrom;
        this.rangeStart = rangeStart;
        this.rangeStop = rangeStop;
    }

    /** Batches loaded so far. For tests that check a range really did skip past batches. */
    public static long batchesLoaded() {
        return BATCHES_LOADED.sum();
    }

    /** Zeroes the batch counter, so a test can measure one query. */
    public static void resetBatchesLoaded() {
        BATCHES_LOADED.reset();
    }

    /** Rows copied into a model other than Arrow so far. For tests that check a range trims. */
    public static long rowsConverted() {
        return ROWS_CONVERTED.sum();
    }

    /** Zeroes the converted-row counter. */
    public static void resetRowsConverted() {
        ROWS_CONVERTED.reset();
    }

    /** True when the file begins with the Arrow IPC file magic. */
    public static boolean isArrowFile(Path p) {
        try (InputStream in = Files.newInputStream(p)) {
            byte[] head = new byte[MAGIC.length];
            int read = in.readNBytes(head, 0, head.length);
            if (read < head.length) return false;
            return java.util.Arrays.equals(head, MAGIC);
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * A view restricted to a range, which for this format means skipping whole record batches.
     *
     * Arrow IPC keeps an index of where each batch is but says nothing about what is in them, so
     * the writer records each batch's genomic span in the file's footer. With that, the reader
     * loads only the batches the range falls in — and a file written without it, by another tool
     * or an older gornew, simply reads as it did before.
     */
    @Override
    public DataSource withRange(String chrom, int start, int stop) {
        return new ArrowFileDataSource(path, schema, chrom, start, stop);
    }

    @Override
    public Schema schema() {
        return schema;
    }

    /** An Arrow file carries its schema, types and all. */
    @Override
    public boolean declaresTypes() {
        return true;
    }

    @Override
    public List<Partition> partitions() {
        return List.of(new FilePartition());
    }

    private final class FilePartition implements Partition {

        @Override
        public Schema schema() {
            return ArrowFileDataSource.this.schema;
        }

        @Override
        public CloseableBatchIterator scan(List<String> projection) {
            return scan(projection, RowModels.defaultModel());
        }

        @Override
        public CloseableBatchIterator scan(List<String> projection, RowModel model) {
            return new BatchIterator(path, columnsFor(projection), schema, model,
                    rangeChrom, rangeStart, rangeStop);
        }
    }

    /** The file column indexes a projection asks for; all of them when it asks for nothing. */
    private int[] columnsFor(List<String> projection) {
        if (projection == null || projection.isEmpty()) {
            int[] all = new int[schema.size()];
            for (int i = 0; i < all.length; i++) all[i] = i;
            return all;
        }
        int[] cols = new int[projection.size()];
        for (int i = 0; i < cols.length; i++) {
            int idx = schema.indexOf(projection.get(i));
            if (idx < 0) {
                throw new IllegalArgumentException(
                        "Column '" + projection.get(i) + "' not found in " + path);
            }
            cols[i] = idx;
        }
        return cols;
    }

    private static final class BatchIterator implements CloseableBatchIterator {

        private final BufferAllocator allocator;
        private final FileChannel channel;
        private final ArrowFileReader reader;
        private final VectorSchemaRoot root;
        private boolean closed;
        private final int[] cols;
        private final Schema outSchema;
        private final DataType[] types;
        private final RowModel model;

        /** Whether a batch is loaded and unconsumed; null until hasNext looks. */
        private Boolean loaded;

        /** The batches worth reading, when a range narrowed them down; null means all of them. */
        private List<org.apache.arrow.vector.ipc.message.ArrowBlock> blocks;
        private int nextBlock;

        /**
         * The range's chromosome, as UTF-8, when each batch is looked at for where the range ends;
         * null to read whole batches. See {@link #trim}.
         */
        private final byte[] trimChrom;
        private final int trimStart;
        private final int trimStop;
        /** The loaded batch's rows to hand out, from {@code lo} up to {@code hi}. */
        private int lo;
        private int hi;
        /** Whether a row of the range's chromosome has been seen, and whether one past it has. */
        private boolean sawChrom;
        private boolean pastRange;

        /** Reused when copying text out to a model that is not Arrow-backed. */
        /** Reused landing space for one string cell's bytes on their way out of Arrow. */
        private byte[] cell = new byte[64];

        BatchIterator(Path path, int[] cols, Schema fileSchema, RowModel model,
                      String rangeChrom, int rangeStart, int rangeStop) {
            this.cols = cols;
            this.outSchema = fileSchema.project(cols);
            this.types = new DataType[cols.length];
            for (int i = 0; i < cols.length; i++) types[i] = outSchema.field(i).type();
            this.model = model;
            // Arrow only moves a buffer between allocators that share a root, so reading for the
            // Arrow model happens in a child of that model's allocator. The child is what the
            // reader's own scratch vectors are charged to, and it goes away with this iterator;
            // the transferred buffers move up to the parent and live as long as their batch.
            this.allocator = model instanceof ArrowRowModel arrow
                    ? arrow.allocator().newChildAllocator("arrow-file-read", 0, Long.MAX_VALUE)
                    : ArrowMemory.newRoot();
            FileChannel ch = null;
            ArrowFileReader rd = null;
            try {
                ch = FileChannel.open(path, StandardOpenOption.READ);
                rd = new ArrowFileReader(ch, allocator);
                this.root = rd.getVectorSchemaRoot();
            } catch (IOException | RuntimeException e) {
                // Nothing has been handed out yet, so unwind everything opened so far.
                closeAll(null, rd, ch);
                allocator.close();
                throw e instanceof IOException io
                        ? new UncheckedIOException("Failed to open " + path, io)
                        : (RuntimeException) e;
            }
            this.channel = ch;
            this.reader = rd;
            if (rangeChrom != null) this.blocks = blocksFor(rangeChrom, rangeStart, rangeStop);
            // Arrow hands its vectors over whole, for nothing; every other model copies each
            // cell, and a range that touches one row of a batch would pay for all of them.
            // Either way the range's end is looked for: the batches recorded as crossing
            // chromosomes are all wanted, and a range would otherwise read on through every one
            // of them to the end of the file.
            boolean trim = rangeChrom != null
                    && fileSchema.size() >= 2
                    && root.getVector(0) instanceof VarCharVector
                    && root.getVector(1) instanceof IntVector;
            this.trimChrom = trim ? rangeChrom.getBytes(StandardCharsets.UTF_8) : null;
            this.trimStart = rangeStart;
            this.trimStop = rangeStop;
        }

        /**
         * The batches whose recorded span overlaps the range, or null when the file carries no
         * spans and every batch has to be read.
         *
         * A batch recorded as crossing a chromosome boundary is always included: the writer marks
         * it rather than describe it, and reading one batch too many is the safe mistake.
         */
        private List<org.apache.arrow.vector.ipc.message.ArrowBlock> blocksFor(
                String chrom, int start, int stop) {
            String recorded = reader.getMetaData() == null ? null
                    : reader.getMetaData().get(ArrowFileSink.BOUNDS_KEY);
            if (recorded == null) return null;
            try {
                List<org.apache.arrow.vector.ipc.message.ArrowBlock> all = reader.getRecordBlocks();
                String[] spans = recorded.split(";", -1);
                if (spans.length != all.size()) return null; // written by something else; read it all
                List<org.apache.arrow.vector.ipc.message.ArrowBlock> wanted = new ArrayList<>();
                for (int i = 0; i < spans.length; i++) {
                    if (overlaps(spans[i], chrom, start, stop)) wanted.add(all.get(i));
                }
                return wanted;
            } catch (IOException e) {
                throw new UncheckedIOException("Failed to read the Arrow batch index", e);
            }
        }

        /** Whether a recorded span can hold a row of the range. */
        private static boolean overlaps(String span, String chrom, int start, int stop) {
            if (span.equals("*")) return true; // crosses chromosomes; not described, so read it
            int colon = span.lastIndexOf(':');
            int dash = span.indexOf('-', colon + 1);
            if (colon < 0 || dash < 0) return true;
            if (!span.regionMatches(0, chrom, 0, colon) || colon != chrom.length()) return false;
            int first = Integer.parseInt(span, colon + 1, dash, 10);
            int last = Integer.parseInt(span, dash + 1, span.length(), 10);
            return first <= stop && last >= start;
        }

        /**
         * Releases the reader's buffers, then the reader, then the channel.
         *
         * The root is closed first and explicitly: a scan that stops early — {@code top} — can
         * leave the reader mid-read, and then its own close throws, which used to skip the vectors
         * it holds and leak them. VectorSchemaRoot.close is idempotent, so the reader closing them
         * again is harmless.
         */
        private static void closeAll(VectorSchemaRoot root, ArrowFileReader reader,
                                     FileChannel channel) {
            if (root != null) root.close();
            try {
                if (reader != null) reader.close();
            } catch (IOException | RuntimeException ignored) {
                // Unwinding; the original failure is the one worth reporting.
            }
            try {
                if (channel != null && channel.isOpen()) channel.close();
            } catch (IOException ignored) {
                // Same.
            }
        }

        @Override
        public boolean hasNext() {
            if (loaded == null) loaded = advance();
            return loaded;
        }

        @Override
        public RecordBatch next() {
            if (!hasNext()) throw new NoSuchElementException();
            loaded = null;
            if (model instanceof ArrowRowModel arrow) return transfer(arrow, root.getRowCount());
            return build(lo, hi - lo);
        }

        /**
         * Loads the next batch with rows to hand out; an empty one carries no rows and no
         * information, and nor does one the range cuts nothing out of.
         */
        private boolean advance() {
            try {
                while (!pastRange && loadNext()) {
                    BATCHES_LOADED.increment();
                    lo = 0;
                    hi = root.getRowCount();
                    if (trimChrom != null) trim();
                    // The Arrow model takes the batch whole, but not one without a row in range.
                    if (hi > lo) return true;
                }
                return false;
            } catch (IOException e) {
                throw new UncheckedIOException("Failed to read Arrow batch", e);
            }
        }

        private boolean loadNext() throws IOException {
            if (blocks == null) return reader.loadNextBatch();
            // Only the batches the range falls in; the rest are never read.
            if (nextBlock >= blocks.size()) return false;
            reader.loadRecordBatch(blocks.get(nextBlock++));
            return true;
        }

        /**
         * Narrows {@code lo}..{@code hi} to the loaded batch's rows in the range, reading only
         * Chrom and Pos.
         *
         * The rows are in genomic order, so the range's rows are one run: those of its chromosome
         * from the start position to the stop. A row past that run — a later position, or another
         * chromosome after the range's — means no later row can be in range either, and reading
         * stops there, as the range filter downstream would stop it; that filter never sees those
         * rows now, so it is this iterator that has to. The filter still runs over what is handed
         * out, so a run cut too wide costs only time. A batch with a null Chrom or Pos is handed
         * out whole: the filter takes a row without a chromosome as the range's own.
         */
        private void trim() {
            VarCharVector chrom = (VarCharVector) root.getVector(0);
            IntVector pos = (IntVector) root.getVector(1);
            int n = hi;
            if (chrom.getNullCount() > 0 || pos.getNullCount() > 0) return;
            int first = n;
            int end = n;
            for (int r = 0; r < n; r++) {
                boolean same = sameChrom(chrom, r);
                if (!same) {
                    if (sawChrom) {
                        end = r;
                        pastRange = true;
                        break;
                    }
                    continue;
                }
                sawChrom = true;
                int p = pos.get(r);
                if (p > trimStop) {
                    end = r;
                    pastRange = true;
                    break;
                }
                if (p >= trimStart && first == n) first = r;
            }
            lo = Math.min(first, end);
            hi = end;
        }

        /** Whether row {@code r}'s chromosome is the range's, compared as bytes. */
        private boolean sameChrom(VarCharVector chrom, int r) {
            int start = chrom.getStartOffset(r);
            int len = chrom.getEndOffset(r) - start;
            if (len != trimChrom.length) return false;
            org.apache.arrow.memory.ArrowBuf data = chrom.getDataBuffer();
            for (int i = 0; i < len; i++) {
                if (data.getByte(start + i) != trimChrom[i]) return false;
            }
            return true;
        }

        /** Rows {@code from} to {@code from + rows} of the loaded batch, in the query's model. */
        private RecordBatch build(int from, int rows) {
            ROWS_CONVERTED.add(rows);
            try (RowModel.BatchBuilder builder = model.newBuilder(outSchema, rows)) {
                if (model.prefersRowOrder()) {
                    // A model that stores a row together has to be filled that way; column at a
                    // time would leave it holding every cell separately until it could lay them
                    // out. See RowModel#prefersRowOrder.
                    FieldVector[] vectors = new FieldVector[cols.length];
                    for (int i = 0; i < cols.length; i++) vectors[i] = root.getVector(cols[i]);
                    for (int r = 0; r < rows; r++) {
                        for (int i = 0; i < cols.length; i++) {
                            copyCell(builder, i, r, vectors[i], from + r);
                        }
                    }
                    return builder.build(rows);
                }
                for (int i = 0; i < cols.length; i++) {
                    copyColumn(builder, i, root.getVector(cols[i]), from, rows);
                }
                return builder.build(rows);
            }
        }

        /**
         * Hands the file's vectors to the query's allocator.
         *
         * The transfer leaves the reader's vector empty, which is exactly right: the reader
         * reallocates it when it loads the next batch, and the batch we return owns the buffers
         * until it is closed.
         */
        private RecordBatch transfer(ArrowRowModel arrow, int rows) {
            List<FieldVector> owned = new ArrayList<>(cols.length);
            try {
                for (int col : cols) {
                    TransferPair pair = root.getVector(col).getTransferPair(arrow.allocator());
                    pair.transfer();
                    owned.add((FieldVector) pair.getTo());
                }
            } catch (RuntimeException e) {
                for (FieldVector v : owned) v.close();
                throw e;
            }
            return arrow.adopt(outSchema, owned, rows);
        }

        /**
         * Copies one string cell out of the Arrow buffer.
         *
         * Arrow holds text as UTF-8 and so do the row models, so the cell's bytes are what both
         * sides want: they are read out of the buffer in one go and handed to the builder as
         * bytes. Reading them one at a time to widen them into characters — which the builder
         * then encoded back — cost a bounds-checked off-heap read per byte to produce exactly
         * the bytes it started from.
         */
        private void setText(RowModel.BatchBuilder builder, int dstCol, int row, VarCharVector v,
                             int src) {
            int start = v.getStartOffset(src);
            int len = v.getEndOffset(src) - start;
            if (cell.length < len) cell = new byte[Integer.highestOneBit(Math.max(64, len)) * 2];
            v.getDataBuffer().getBytes(start, cell, 0, len);
            builder.setFromText(dstCol, row, cell, 0, len);
        }

        /** Cell {@code src} of a vector into row {@code row}, for the row-at-a-time path. */
        private void copyCell(RowModel.BatchBuilder builder, int dstCol, int row, FieldVector v,
                              int src) {
            if (v.isNull(src)) {
                builder.setNull(dstCol, row);
                return;
            }
            switch (types[dstCol]) {
                case STRING -> setText(builder, dstCol, row, (VarCharVector) v, src);
                case INT -> builder.setInt(dstCol, row, ((IntVector) v).get(src));
                case LONG -> builder.setLong(dstCol, row, ((BigIntVector) v).get(src));
                case DOUBLE -> builder.setDouble(dstCol, row, ((Float8Vector) v).get(src));
                case BOOLEAN -> builder.setBoolean(dstCol, row, ((BitVector) v).get(src) != 0);
            }
        }

        /**
         * Hands a text column to a builder that takes one whole: its bytes and offsets read out of
         * the Arrow buffers in one go each, rather than a value at a time.
         */
        private boolean textColumn(RowModel.BatchBuilder builder, int dstCol, VarCharVector s,
                                   int from, int rows) {
            if (rows == 0) return false;
            int base = s.getStartOffset(from);
            int[] offsets = new int[rows + 1];
            org.gorpipe.gornew.api.NullBitmap nulls = new org.gorpipe.gornew.api.NullBitmap(rows);
            for (int r = 0; r < rows; r++) {
                offsets[r] = s.getStartOffset(from + r) - base;
                if (s.isNull(from + r)) nulls.setNull(r);
            }
            int end = s.getEndOffset(from + rows - 1);
            offsets[rows] = end - base;
            byte[] bytes = new byte[end - base];
            s.getDataBuffer().getBytes(base, bytes, 0, bytes.length);
            return builder.setTextColumn(dstCol, bytes, offsets, nulls, rows);
        }

        private void copyColumn(RowModel.BatchBuilder builder, int dstCol, FieldVector v,
                                int from, int rows) {
            switch (types[dstCol]) {
                case STRING -> {
                    VarCharVector s = (VarCharVector) v;
                    if (textColumn(builder, dstCol, s, from, rows)) return;
                    for (int r = 0; r < rows; r++) {
                        if (s.isNull(from + r)) builder.setNull(dstCol, r);
                        else setText(builder, dstCol, r, s, from + r);
                    }
                }
                case INT -> {
                    IntVector i = (IntVector) v;
                    for (int r = 0; r < rows; r++) {
                        if (i.isNull(from + r)) builder.setNull(dstCol, r);
                        else builder.setInt(dstCol, r, i.get(from + r));
                    }
                }
                case LONG -> {
                    BigIntVector l = (BigIntVector) v;
                    for (int r = 0; r < rows; r++) {
                        if (l.isNull(from + r)) builder.setNull(dstCol, r);
                        else builder.setLong(dstCol, r, l.get(from + r));
                    }
                }
                case DOUBLE -> {
                    Float8Vector d = (Float8Vector) v;
                    for (int r = 0; r < rows; r++) {
                        if (d.isNull(from + r)) builder.setNull(dstCol, r);
                        else builder.setDouble(dstCol, r, d.get(from + r));
                    }
                }
                case BOOLEAN -> {
                    BitVector b = (BitVector) v;
                    for (int r = 0; r < rows; r++) {
                        if (b.isNull(from + r)) builder.setNull(dstCol, r);
                        else builder.setBoolean(dstCol, r, b.get(from + r) != 0);
                    }
                }
            }
        }

        /**
         * Closes the reader's own buffers. Batches already handed out are unaffected: their
         * buffers were transferred to the query's allocator, so they outlive this iterator and are
         * freed when they are closed.
         */
        @Override
        public void close() {
            if (closed) return;
            closed = true;
            closeAll(root, reader, channel);
            allocator.close();
        }
    }
}
