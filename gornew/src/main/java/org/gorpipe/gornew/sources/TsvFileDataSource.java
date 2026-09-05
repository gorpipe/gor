package org.gorpipe.gornew.sources;

import org.gorpipe.gornew.api.BooleanColumn;
import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataSource;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.DoubleColumn;
import org.gorpipe.gornew.api.IntColumn;
import org.gorpipe.gornew.api.NullBitmap;
import org.gorpipe.gornew.api.Partition;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.api.StringColumn;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.concurrent.Callable;

public final class TsvFileDataSource implements DataSource {
    private static final int BATCH_SIZE = 1024;

    private final Callable<BufferedReader> streamFactory;
    private final Schema schema;
    private final int headerLines;

    public TsvFileDataSource(Path file, Schema schema) {
        this(() -> Files.newBufferedReader(file, StandardCharsets.UTF_8), schema, 1);
    }

    public TsvFileDataSource(Path file, Schema schema, int headerLines) {
        this(() -> Files.newBufferedReader(file, StandardCharsets.UTF_8), schema, headerLines);
    }

    public TsvFileDataSource(Callable<BufferedReader> streamFactory, Schema schema) {
        this(streamFactory, schema, 1);
    }

    public TsvFileDataSource(Callable<BufferedReader> streamFactory, Schema schema, int headerLines) {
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
                try {
                    return new It(streamFactory.call(), indexes, outSchema, headerLines);
                } catch (IOException e) {
                    throw new UncheckedIOException("Failed to open TSV source", e);
                } catch (Exception e) {
                    throw new IllegalStateException("Failed to open TSV source", e);
                }
            }
        });
    }

    private final class It implements CloseableBatchIterator {
        private final BufferedReader reader;
        private final int[] indexes;
        private final Schema outSchema;
        private String peeked;
        private boolean closed;
        private int headersLeft;

        It(BufferedReader r, int[] indexes, Schema outSchema, int headerLines) {
            this.reader = r;
            this.indexes = indexes;
            this.outSchema = outSchema;
            this.headersLeft = headerLines;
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
            Object[] builders = new Object[ncols];
            NullBitmap[] nulls = new NullBitmap[ncols];
            for (int c = 0; c < ncols; c++) {
                nulls[c] = new NullBitmap(BATCH_SIZE);
                builders[c] = switch (outSchema.field(c).type()) {
                    case STRING -> new String[BATCH_SIZE];
                    case INT -> new int[BATCH_SIZE];
                    case LONG, DOUBLE -> new double[BATCH_SIZE];
                    case BOOLEAN -> new boolean[BATCH_SIZE];
                };
            }
            int n = 0;
            while (n < BATCH_SIZE && peeked != null) {
                String line = peeked;
                peeked = readLine();
                String[] vals = splitTsv(line, schema.size());
                for (int c = 0; c < ncols; c++) {
                    String text = vals[indexes[c]];
                    if (text.isEmpty()) {
                        nulls[c].setNull(n);
                        continue;
                    }
                    switch (outSchema.field(c).type()) {
                        case STRING -> ((String[]) builders[c])[n] = text;
                        case INT -> ((int[]) builders[c])[n] = Integer.parseInt(text);
                        case LONG, DOUBLE -> ((double[]) builders[c])[n] = Double.parseDouble(text);
                        case BOOLEAN -> ((boolean[]) builders[c])[n] = Boolean.parseBoolean(text);
                    }
                }
                n++;
            }
            List<ColumnVector> cols = new ArrayList<>(ncols);
            for (int c = 0; c < ncols; c++) {
                NullBitmap nb = n == BATCH_SIZE ? nulls[c] : truncate(nulls[c], n);
                cols.add(switch (outSchema.field(c).type()) {
                    case STRING -> new StringColumn(trimS((String[]) builders[c], n), nb);
                    case INT -> new IntColumn(trimI((int[]) builders[c], n), nb);
                    case LONG, DOUBLE -> new DoubleColumn(trimD((double[]) builders[c], n), nb);
                    case BOOLEAN -> new BooleanColumn(trimB((boolean[]) builders[c], n), nb);
                });
            }
            return new RecordBatch(outSchema, cols, n);
        }

        @Override
        public void close() {
            if (closed) return;
            closed = true;
            try { reader.close(); } catch (IOException ignored) {}
        }
    }

    /**
     * Splits a tab-separated line into exactly {@code expected} fields. Lines with fewer tabs than
     * the header declared are padded with empty strings rather than failing — a ragged row must
     * read back as nulls, not as a StringIndexOutOfBoundsException mid-scan.
     */
    private static String[] splitTsv(String line, int expected) {
        String[] out = new String[expected];
        int from = 0;
        int len = line.length();
        for (int c = 0; c < expected; c++) {
            if (from > len) {
                out[c] = "";
                continue;
            }
            int to = line.indexOf('\t', from);
            if (to < 0) to = len;
            out[c] = line.substring(from, to);
            from = to + 1;
        }
        return out;
    }

    private static NullBitmap truncate(NullBitmap src, int n) {
        NullBitmap o = new NullBitmap(n);
        for (int i = 0; i < n; i++) if (src.isNull(i)) o.setNull(i);
        return o;
    }

    private static String[] trimS(String[] a, int n) { if (n == a.length) return a; String[] o = new String[n]; System.arraycopy(a, 0, o, 0, n); return o; }
    private static int[] trimI(int[] a, int n) { if (n == a.length) return a; int[] o = new int[n]; System.arraycopy(a, 0, o, 0, n); return o; }
    private static double[] trimD(double[] a, int n) { if (n == a.length) return a; double[] o = new double[n]; System.arraycopy(a, 0, o, 0, n); return o; }
    private static boolean[] trimB(boolean[] a, int n) { if (n == a.length) return a; boolean[] o = new boolean[n]; System.arraycopy(a, 0, o, 0, n); return o; }
}
