package org.gorpipe.gornew.physical;

import htsjdk.samtools.util.BlockCompressedOutputStream;
import org.gorpipe.gor.binsearch.GorIndexType;
import org.gorpipe.gor.binsearch.GorZipLexOutputStream;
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

    /**
     * Writes the rows to a hidden file beside the target and moves it into place once they are
     * all written, so a query that fails partway — a PGOR partition among them — leaves no
     * half-written file that reads as a whole one, and whatever file was there before stays as it
     * was. Old gorpipe writes the target itself and leaves what it got to. A target that is there
     * and is not a regular file, a named pipe say, is written as it is.
     */
    @Override
    public CloseableBatchIterator execute(ExecutionContext ctx) {
        Path target = resolvePath(ctx);
        try {
            Path parent = target.toAbsolutePath().getParent();
            if (parent != null && !Files.isDirectory(parent)) Files.createDirectories(parent);
        } catch (IOException e) {
            throw new RuntimeException("Failed to open " + path + " for writing", e);
        }
        boolean inPlace = Files.exists(target) && !Files.isRegularFile(target);
        Path out = inPlace ? target : partialFor(target);
        boolean written = false;
        try {
            if (isGorz()) writeGorz(out, ctx);
            else if (isArrow()) writeArrow(out, ctx);
            else writeText(out, ctx);
            if (!inPlace) moveIntoPlace(out, target);
            written = true;
        } finally {
            if (!written && !inPlace) {
                try {
                    Files.deleteIfExists(out);
                } catch (IOException ignored) {
                    // The failure that got us here is the one to report.
                }
            }
        }
        return emptyResult();
    }

    /** A new hidden file beside {@code target}, to write to before it takes the target's place. */
    private Path partialFor(Path target) {
        Path dir = target.toAbsolutePath().getParent();
        try {
            return Files.createTempFile(dir, "." + target.getFileName() + ".", ".partial");
        } catch (IOException e) {
            throw new RuntimeException("Failed to open " + path + " for writing", e);
        }
    }

    private void moveIntoPlace(Path from, Path target) {
        try {
            try {
                Files.move(from, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException notHere) {
                Files.move(from, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            throw new RuntimeException("Failed to write " + path, e);
        }
    }

    private void writeText(Path p, ExecutionContext ctx) {
        Writer writer = openWriter(p);
        writeHeader(writer, input.schema());
        try (CloseableBatchIterator inner = input.execute(ctx)) {
            while (inner.hasNext()) {
                try (RecordBatch b = inner.next()) {
                    writeBatch(writer, b);
                    rowsOut.addAndGet(b.rowCount());
                }
            }
        } finally {
            try {
                writer.close();
            } catch (IOException e) {
                throw new RuntimeException("Failed to close writer for " + path, e);
            }
        }
    }

    private boolean isGorz() {
        return path.toLowerCase().endsWith(".gorz");
    }

    private boolean isArrow() {
        return path.toLowerCase().endsWith(".arrow");
    }

    /**
     * Writes an Arrow IPC file, which unlike every other output format keeps the column types the
     * query produced — so a pipeline can materialize an intermediate result and read it back
     * without re-inferring or re-parsing anything.
     */
    private void writeArrow(Path p, ExecutionContext ctx) {
        try (org.gorpipe.gornew.arrow.ArrowFileSink sink =
                     new org.gorpipe.gornew.arrow.ArrowFileSink(p, input.schema(),
                             ctx.rowModel() instanceof org.gorpipe.gornew.arrow.ArrowRowModel a
                                     ? a.allocator() : null);
             CloseableBatchIterator inner = input.execute(ctx)) {
            while (inner.hasNext()) {
                try (RecordBatch b = inner.next()) {
                    // Closed right after: an Arrow batch's own vectors can go to the file as
                    // they are.
                    rowsOut.addAndGet(b.rowCount());
                    sink.writeOwned(b);
                }
            }
        }
    }

    /**
     * Writes real GORZ framing through the old engine's own writer, so old gorpipe can read what
     * gornew produces. gornew used to emit BGZF here, which old gorpipe does not recognise at all.
     *
     * A GORZ file carries a single tab-separated header line with no leading '#' and no ##types
     * pragma: everything after the header is a compressed block keyed on the chrom and pos of its
     * last row, so a pragma line would be framed as data and its missing key would corrupt the
     * file. Type information is therefore lost on .gorz output, exactly as in old gorpipe.
     */
    private void writeGorz(Path p, ExecutionContext ctx) {

        List<org.gorpipe.gornew.api.Field> fs = input.schema().fields();
        StringBuilder header = new StringBuilder();
        for (int i = 0; i < fs.size(); i++) {
            if (i > 0) header.append('\t');
            header.append(fs.get(i).name());
        }

        // No index by default, matching old gorpipe's WRITE — an index is opt-in there too.
        try (GorZipLexOutputStream out = new GorZipLexOutputStream(
                p.toString(), false, false, false, false, GorIndexType.NONE)) {
            out.setHeader(header.toString());
            StringBuilder line = new StringBuilder();
            try (CloseableBatchIterator inner = input.execute(ctx)) {
                while (inner.hasNext()) {
                    try (RecordBatch b = inner.next()) {
                        int ncols = b.schema().size();
                        for (int r = 0; r < b.rowCount(); r++) {
                            line.setLength(0);
                            for (int c = 0; c < ncols; c++) {
                                if (c > 0) line.append('\t');
                                ColumnVector v = b.column(c);
                                if (!v.isNull(r)) v.appendTo(line, r);
                            }
                            out.write(line.toString());
                        }
                        rowsOut.addAndGet(b.rowCount());
                    }
                }
            }
        } catch (IOException e) {
            throw new RuntimeException("Failed to write GORZ to " + path, e);
        }
    }

    private static CloseableBatchIterator emptyResult() {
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
            // .gorz never reaches here — it goes through writeGorz. .gz stays block-gzip, which
            // any gzip reader accepts.
            OutputStream out = path.endsWith(".gz")
                    ? new BlockCompressedOutputStream(p.toFile())
                    : Files.newOutputStream(p);
            return new BufferedWriter(new OutputStreamWriter(out, StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new RuntimeException("Failed to open " + path + " for writing", e);
        }
    }

    /**
     * Writes the types pragma and then the column header.
     *
     * The order matters for compatibility: old gorpipe treats the first line beginning with '#' as
     * the header and everything after it as data, so a pragma below the header is parsed as a row
     * and fails the query on its missing chrom and pos columns. Above the header it is skipped.
     */
    private static void writeHeader(Writer w, Schema schema) {
        try {
            List<org.gorpipe.gornew.api.Field> fs = schema.fields();
            w.write("##types:");
            for (int i = 0; i < fs.size(); i++) {
                if (i > 0) w.write(',');
                w.write(typeCode(fs.get(i).type()));
            }
            w.write('\n');
            w.write('#');
            for (int i = 0; i < fs.size(); i++) {
                if (i > 0) w.write('\t');
                w.write(fs.get(i).name());
            }
            w.write('\n');
        } catch (IOException e) {
            throw new RuntimeException("Write failed", e);
        }
    }

    private static char typeCode(DataType type) {
        return org.gorpipe.gornew.sources.NativeSchemaInference.typeCode(type);
    }

    private static void writeBatch(Writer w, RecordBatch b) {
        try {
            int ncols = b.schema().size();
            // Values are appended into one reused row builder rather than each becoming a String.
            StringBuilder line = new StringBuilder();
            for (int r = 0; r < b.rowCount(); r++) {
                line.setLength(0);
                for (int c = 0; c < ncols; c++) {
                    if (c > 0) line.append('\t');
                    ColumnVector v = b.column(c);
                    if (!v.isNull(r)) v.appendTo(line, r);
                }
                line.append('\n');
                w.append(line);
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
