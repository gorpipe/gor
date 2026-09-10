package org.gorpipe.gornew.arrow;

import org.apache.arrow.memory.ArrowBuf;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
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
public final class ArrowFileDataSource implements DataSource {

    private static final byte[] MAGIC = "ARROW1".getBytes(StandardCharsets.US_ASCII);

    private final Path path;
    private final Schema schema;

    public ArrowFileDataSource(Path path) {
        this.path = path;
        try (BufferAllocator allocator = new RootAllocator(Long.MAX_VALUE);
             FileChannel channel = FileChannel.open(path, StandardOpenOption.READ);
             ArrowFileReader reader = new ArrowFileReader(channel, allocator)) {
            this.schema = ArrowSchemas.toGornew(reader.getVectorSchemaRoot().getSchema());
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read Arrow schema from " + path, e);
        }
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

    @Override
    public Schema schema() {
        return schema;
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
            return new BatchIterator(path, columnsFor(projection), schema, model);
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

        /** Reused when copying text out to a model that is not Arrow-backed. */
        private final org.gorpipe.gornew.api.CharWindow window = new org.gorpipe.gornew.api.CharWindow();
        private char[] chars = new char[64];

        BatchIterator(Path path, int[] cols, Schema fileSchema, RowModel model) {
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
                    : new RootAllocator(Long.MAX_VALUE);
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
            return build(root.getRowCount());
        }

        /** Loads the next non-empty batch; an empty one carries no rows and no information. */
        private boolean advance() {
            try {
                while (reader.loadNextBatch()) {
                    if (root.getRowCount() > 0) return true;
                }
                return false;
            } catch (IOException e) {
                throw new UncheckedIOException("Failed to read Arrow batch", e);
            }
        }

        private RecordBatch build(int rows) {
            if (model instanceof ArrowRowModel arrow) {
                return transfer(arrow, rows);
            }
            try (RowModel.BatchBuilder builder = model.newBuilder(outSchema, rows)) {
                for (int i = 0; i < cols.length; i++) {
                    copyColumn(builder, i, root.getVector(cols[i]), rows);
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
         * Copies one string cell out of the Arrow buffer without a String in between.
         *
         * {@code VarCharVector.get} hands back a fresh byte[] per value, and turning that into a
         * String only to have the row model copy the characters out again pays twice for the same
         * bytes. The characters go into a reused window instead, which the builder bulk-copies.
         * Only a value outside ASCII needs the UTF-8 decoder, and then a String is unavoidable.
         */
        private void setText(RowModel.BatchBuilder builder, int dstCol, int row, VarCharVector v) {
            int start = v.getStartOffset(row);
            int end = v.getEndOffset(row);
            int len = end - start;
            ArrowBuf data = v.getDataBuffer();
            if (chars.length < len) chars = new char[Integer.highestOneBit(Math.max(64, len)) * 2];
            for (int i = 0; i < len; i++) {
                byte b = data.getByte(start + i);
                if (b < 0) {
                    // Decoded into the same window rather than through a String.
                    int decoded = Utf8.decode(data, start, end, chars, 0);
                    window.set(chars, decoded);
                    builder.setFromText(dstCol, row, window, 0, decoded);
                    return;
                }
                chars[i] = (char) b;
            }
            window.set(chars, len);
            builder.setFromText(dstCol, row, window, 0, len);
        }

        private void copyColumn(RowModel.BatchBuilder builder, int dstCol, FieldVector v, int rows) {
            switch (types[dstCol]) {
                case STRING -> {
                    VarCharVector s = (VarCharVector) v;
                    for (int r = 0; r < rows; r++) {
                        if (s.isNull(r)) builder.setNull(dstCol, r);
                        else setText(builder, dstCol, r, s);
                    }
                }
                case INT -> {
                    IntVector i = (IntVector) v;
                    for (int r = 0; r < rows; r++) {
                        if (i.isNull(r)) builder.setNull(dstCol, r);
                        else builder.setInt(dstCol, r, i.get(r));
                    }
                }
                case LONG -> {
                    BigIntVector l = (BigIntVector) v;
                    for (int r = 0; r < rows; r++) {
                        if (l.isNull(r)) builder.setNull(dstCol, r);
                        else builder.setLong(dstCol, r, l.get(r));
                    }
                }
                case DOUBLE -> {
                    Float8Vector d = (Float8Vector) v;
                    for (int r = 0; r < rows; r++) {
                        if (d.isNull(r)) builder.setNull(dstCol, r);
                        else builder.setDouble(dstCol, r, d.get(r));
                    }
                }
                case BOOLEAN -> {
                    BitVector b = (BitVector) v;
                    for (int r = 0; r < rows; r++) {
                        if (b.isNull(r)) builder.setNull(dstCol, r);
                        else builder.setBoolean(dstCol, r, b.get(r) != 0);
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
