package org.gorpipe.gornew.arrow;

import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.BitVector;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.Float8Vector;
import org.apache.arrow.vector.IntVector;
import org.apache.arrow.vector.VarCharVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.ipc.ArrowFileWriter;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.Schema;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Writes batches to an Arrow IPC file, one Arrow record batch per gornew batch.
 *
 * Types survive the round trip, which is the reason to write this format rather than .gorz: a
 * GORZ file carries only column names, so a numeric column read back from one is text again. An
 * Arrow file read back through {@link ArrowFileDataSource} has the schema the query produced.
 *
 * Each batch's first and last genomic position are recorded and written into the file's footer,
 * so a reader answering a range can skip whole batches without reading them. Arrow IPC has no
 * per-batch statistics of its own; the footer's custom metadata is where they can go.
 *
 * A batch the caller is done with ({@link #writeOwned}) whose own vectors are of exactly the
 * file's types — the Arrow row model's batches, read from an Arrow file or built by a step — is
 * written from memory as it is: its vectors are moved into the writer, not a value copied. Any
 * other batch — borrowed from a parent, projected, a number held as text, another model's — is
 * copied into the writer's own vectors, allocation-free: values go straight into the vectors,
 * and a string column is written byte for byte through a reused buffer whenever it is ASCII.
 */
public final class ArrowFileSink implements AutoCloseable {

    /** Footer key under which each batch's genomic span is recorded. */
    static final String BOUNDS_KEY = "gor.batch.bounds";

    private final BufferAllocator allocator;
    private final DataType[] types;
    private final FileChannel channel;
    private final VectorSchemaRoot root;
    private final ArrowFileWriter writer;
    private final StringBuilder text = new StringBuilder();
    private byte[] ascii = new byte[64];
    private boolean closed;
    /** Written into the footer at close; the writer holds the same map. */
    private final Map<String, String> metadata = new LinkedHashMap<>();
    /** One entry per batch: chromosome, first position, last position. */
    private final StringBuilder bounds = new StringBuilder();
    private final boolean genomic;

    public ArrowFileSink(Path path, Schema schema) {
        this(path, schema, null);
    }

    /**
     * @param query the allocator of the query's Arrow row model, or null for none: under that
     *              model the writer allocates from it, which is what lets a batch's own vectors
     *              move into the writer — Arrow moves buffers only within one root allocator
     */
    public ArrowFileSink(Path path, Schema schema, BufferAllocator query) {
        this.allocator = query == null ? ArrowMemory.newRoot()
                : query.newChildAllocator("arrow-file-sink", 0, Long.MAX_VALUE);
        this.types = new DataType[schema.size()];
        for (int c = 0; c < types.length; c++) types[c] = schema.field(c).type();
        // Bounds are only meaningful for a genomically ordered file, which is what Chrom and Pos
        // in the first two columns mean.
        this.genomic = schema.genomicOrdered() && schema.size() >= 2
                && schema.field(1).type() == DataType.INT;

        FileChannel ch = null;
        VectorSchemaRoot r = null;
        ArrowFileWriter w = null;
        try {
            ch = FileChannel.open(path, StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
            r = VectorSchemaRoot.create(ArrowSchemas.toArrow(schema), allocator);
            w = new ArrowFileWriter(r, null, ch, metadata);
            w.start();
        } catch (IOException | RuntimeException e) {
            closeAll(w, r, ch);
            allocator.close();
            throw e instanceof IOException io
                    ? new UncheckedIOException("Failed to open " + path + " for writing", io)
                    : (RuntimeException) e;
        }
        this.channel = ch;
        this.root = r;
        this.writer = w;
    }

    /** Batches written straight from their own vectors. For tests. */
    private static final java.util.concurrent.atomic.LongAdder DIRECT = new java.util.concurrent.atomic.LongAdder();

    static long directWrites() {
        return DIRECT.sum();
    }

    /**
     * Appends one batch the caller is about to close: its own vectors, if they are exactly the
     * file's, are moved into the writer and written from memory as they are, which leaves the
     * batch empty. Otherwise it is copied, as {@link #write} does.
     */
    public void writeOwned(RecordBatch batch) {
        int rows = batch.rowCount();
        if (rows == 0) return;
        List<FieldVector> vectors = batch instanceof ArrowRecordBatch ab ? ab.ownVectors() : null;
        if (vectors == null || !sameTypes(vectors, rows)) {
            write(batch);
            return;
        }
        // The bounds read the batch's columns, which the move leaves empty.
        if (genomic) recordBounds(batch, rows);
        for (int c = 0; c < types.length; c++) {
            vectors.get(c).makeTransferPair(root.getVector(c)).transfer();
        }
        root.setRowCount(rows);
        try {
            writer.writeBatch();
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to write Arrow batch", e);
        }
        DIRECT.increment();
    }

    /** Whether each vector is of the very type the file's column is, holding the batch's rows. */
    private boolean sameTypes(List<FieldVector> vectors, int rows) {
        if (vectors.size() != types.length) return false;
        for (int c = 0; c < types.length; c++) {
            FieldVector v = vectors.get(c);
            if (v.getMinorType() != root.getVector(c).getMinorType() || v.getValueCount() < rows) {
                return false;
            }
        }
        return true;
    }

    /** Appends one batch. The caller keeps ownership of it. */
    public void write(RecordBatch batch) {
        int rows = batch.rowCount();
        if (rows == 0) return;
        // Resets every vector, including the validity buffers, before this batch is filled.
        root.allocateNew();
        for (int c = 0; c < types.length; c++) {
            fill(root.getVector(c), c, batch.column(c), rows);
        }
        if (genomic) recordBounds(batch, rows);
        root.setRowCount(rows);
        try {
            writer.writeBatch();
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to write Arrow batch", e);
        }
    }

    /**
     * Notes where this batch begins and ends, for the footer.
     *
     * The rows are in genomic order, so the first and last carry the whole batch's span. A batch
     * that crosses a chromosome boundary is recorded as spanning neither: the reader then reads
     * it rather than risk skipping a row, which is the safe way round.
     */
    private void recordBounds(RecordBatch batch, int rows) {
        ColumnVector chrom = batch.column(0);
        ColumnVector pos = batch.column(1);
        text.setLength(0);
        chrom.appendTo(text, 0);
        String first = text.toString();
        text.setLength(0);
        chrom.appendTo(text, rows - 1);
        String last = text.toString();
        if (bounds.length() > 0) bounds.append(';');
        if (!first.equals(last)) {
            bounds.append('*');
            return;
        }
        bounds.append(first).append(':').append(pos.getInt(0)).append('-').append(pos.getInt(rows - 1));
    }

    private void fill(FieldVector out, int col, ColumnVector src, int rows) {
        switch (types[col]) {
            case STRING -> {
                VarCharVector v = (VarCharVector) out;
                for (int r = 0; r < rows; r++) {
                    if (src.isNull(r)) v.setNull(r);
                    else setText(v, r, src);
                }
            }
            case INT -> {
                IntVector v = (IntVector) out;
                for (int r = 0; r < rows; r++) {
                    if (src.isNull(r)) v.setNull(r);
                    else v.setSafe(r, src.getInt(r));
                }
            }
            case LONG -> {
                BigIntVector v = (BigIntVector) out;
                for (int r = 0; r < rows; r++) {
                    if (src.isNull(r)) v.setNull(r);
                    else v.setSafe(r, src.getLong(r));
                }
            }
            case DOUBLE -> {
                Float8Vector v = (Float8Vector) out;
                for (int r = 0; r < rows; r++) {
                    if (src.isNull(r)) v.setNull(r);
                    else v.setSafe(r, src.getDouble(r));
                }
            }
            case BOOLEAN -> {
                BitVector v = (BitVector) out;
                for (int r = 0; r < rows; r++) {
                    if (src.isNull(r)) v.setNull(r);
                    else v.setSafe(r, src.getBoolean(r) ? 1 : 0);
                }
            }
        }
    }

    /**
     * Writes one string cell without allocating, for the ASCII that genomic columns are.
     *
     * {@link ColumnVector#appendTo} renders into the reused builder, so a value already held as
     * bytes is not turned into a String on the way out. Only a value with a character outside
     * ASCII materializes one, so the UTF-8 encoder can handle it.
     */
    private void setText(VarCharVector v, int row, ColumnVector src) {
        if (src.holdsText()) {
            // Already UTF-8 bytes — the heap model's text, a line: copied as they are.
            int len = src.byteLength(row);
            if (ascii.length < len) ascii = new byte[Math.max(64, Integer.highestOneBit(len) << 1)];
            v.setSafe(row, ascii, 0, src.copyBytes(row, ascii, 0));
            return;
        }
        text.setLength(0);
        src.appendTo(text, row);
        int len = text.length();
        if (ascii.length < len) {
            ascii = new byte[Math.max(64, Integer.highestOneBit(len) << 1)];
        }
        for (int i = 0; i < len; i++) {
            char ch = text.charAt(i);
            if (ch > 0x7f) {
                v.setSafe(row, text.toString().getBytes(StandardCharsets.UTF_8));
                return;
            }
            ascii[i] = (byte) ch;
        }
        v.setSafe(row, ascii, 0, len);
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        // Into the map the writer already holds, before the footer that carries it is written.
        if (genomic && bounds.length() > 0) metadata.put(BOUNDS_KEY, bounds.toString());
        try {
            writer.end();
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to finish Arrow file", e);
        } finally {
            closeAll(writer, root, channel);
            allocator.close();
        }
    }

    private static void closeAll(ArrowFileWriter writer, VectorSchemaRoot root, FileChannel channel) {
        if (writer != null) writer.close();
        if (root != null) root.close();
        try {
            if (channel != null && channel.isOpen()) channel.close();
        } catch (IOException ignored) {
            // Same.
        }
    }
}
