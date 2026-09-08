package org.gorpipe.gornew.arrow;

import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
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

/**
 * Writes batches to an Arrow IPC file, one Arrow record batch per gornew batch.
 *
 * Types survive the round trip, which is the reason to write this format rather than .gorz: a
 * GORZ file carries only column names, so a numeric column read back from one is text again. An
 * Arrow file read back through {@link ArrowFileDataSource} has the schema the query produced.
 *
 * The batch is copied into the writer's own vectors rather than written from the query's. Even
 * under the Arrow row model the incoming vectors may be borrowed from a parent batch, projected
 * into a different column order, or of a narrower type than the file's — so this always copies,
 * and keeps the copy allocation-free: values go straight into the vectors, and a string column is
 * written byte for byte through a reused buffer whenever it is ASCII.
 */
public final class ArrowFileSink implements AutoCloseable {

    private final BufferAllocator allocator = new RootAllocator(Long.MAX_VALUE);
    private final DataType[] types;
    private final FileChannel channel;
    private final VectorSchemaRoot root;
    private final ArrowFileWriter writer;
    private final StringBuilder text = new StringBuilder();
    private byte[] ascii = new byte[64];
    private boolean closed;

    public ArrowFileSink(Path path, Schema schema) {
        this.types = new DataType[schema.size()];
        for (int c = 0; c < types.length; c++) types[c] = schema.field(c).type();

        FileChannel ch = null;
        VectorSchemaRoot r = null;
        ArrowFileWriter w = null;
        try {
            ch = FileChannel.open(path, StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
            r = VectorSchemaRoot.create(ArrowSchemas.toArrow(schema), allocator);
            w = new ArrowFileWriter(r, null, ch);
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

    /** Appends one batch. The caller keeps ownership of it. */
    public void write(RecordBatch batch) {
        int rows = batch.rowCount();
        if (rows == 0) return;
        // Resets every vector, including the validity buffers, before this batch is filled.
        root.allocateNew();
        for (int c = 0; c < types.length; c++) {
            fill(root.getVector(c), c, batch.column(c), rows);
        }
        root.setRowCount(rows);
        try {
            writer.writeBatch();
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to write Arrow batch", e);
        }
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
