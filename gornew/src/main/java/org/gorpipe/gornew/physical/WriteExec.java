package org.gorpipe.gornew.physical;

import htsjdk.samtools.util.BlockCompressedOutputStream;
import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.ExecutionContext;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.Schema;

import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.concurrent.atomic.AtomicLong;

public final class WriteExec implements PhysicalPlan {

    private final PhysicalPlan input;
    private final String path;
    private final AtomicLong rowsOut = new AtomicLong();

    public WriteExec(PhysicalPlan input, String path) {
        this.input = input;
        this.path = path;
    }

    @Override
    public Schema schema() {
        return input.schema();
    }

    @Override
    public CloseableBatchIterator execute(ExecutionContext ctx) {
        Writer writer = openWriter(resolvePath(ctx));
        writeHeader(writer, input.schema());
        try (CloseableBatchIterator inner = input.execute(ctx)) {
            while (inner.hasNext()) {
                RecordBatch b = inner.next();
                writeBatch(writer, b);
                rowsOut.addAndGet(b.rowCount());
            }
        } finally {
            try {
                writer.close();
            } catch (IOException e) {
                throw new RuntimeException("Failed to close writer for " + path, e);
            }
        }
        // WRITE is terminal — emit no rows downstream to match old gorpipe.
        return new CloseableBatchIterator() {
            @Override
            public boolean hasNext() { return false; }

            @Override
            public RecordBatch next() { throw new NoSuchElementException(); }

            @Override
            public void close() {}
        };
    }

    private Path resolvePath(ExecutionContext ctx) {
        Path p = Paths.get(path);
        return p.isAbsolute() ? p : ctx.projectRoot().resolve(p);
    }

    private Writer openWriter(Path p) {
        try {
            Path parent = p.getParent();
            if (parent != null && !Files.isDirectory(parent)) {
                Files.createDirectories(parent);
            }
            OutputStream out;
            if (path.endsWith(".gorz") || path.endsWith(".gz")) {
                out = new BlockCompressedOutputStream(p.toFile());
            } else {
                out = Files.newOutputStream(p);
            }
            return new BufferedWriter(new OutputStreamWriter(out, StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new RuntimeException("Failed to open " + path + " for writing", e);
        }
    }

    private static void writeHeader(Writer w, Schema schema) {
        try {
            List<org.gorpipe.gornew.api.Field> fs = schema.fields();
            w.write('#');
            for (int i = 0; i < fs.size(); i++) {
                if (i > 0) w.write('\t');
                w.write(fs.get(i).name());
            }
            w.write('\n');
            w.write("##types:");
            for (int i = 0; i < fs.size(); i++) {
                if (i > 0) w.write(',');
                w.write(typeCode(fs.get(i).type()));
            }
            w.write('\n');
        } catch (IOException e) {
            throw new RuntimeException("Write failed", e);
        }
    }

    private static char typeCode(DataType type) {
        return switch (type) {
            case INT -> 'I';
            case LONG -> 'L';
            case DOUBLE -> 'D';
            case BOOLEAN -> 'B';
            default -> 'S';
        };
    }

    private static void writeBatch(Writer w, RecordBatch b) {
        try {
            int ncols = b.schema().size();
            for (int r = 0; r < b.rowCount(); r++) {
                for (int c = 0; c < ncols; c++) {
                    if (c > 0) w.write('\t');
                    ColumnVector v = b.column(c);
                    if (!v.isNull(r)) w.write(v.getString(r));
                }
                w.write('\n');
            }
        } catch (IOException e) {
            throw new RuntimeException("Write failed", e);
        }
    }

    @Override
    public List<PhysicalPlan> children() {
        return List.of(input);
    }

    @Override
    public long rowsOut() {
        return rowsOut.get();
    }

    @Override
    public String toString() {
        return "WriteExec(" + path + ")";
    }

    @SuppressWarnings("unused")
    static File dummy() {
        return null;
    }
}
