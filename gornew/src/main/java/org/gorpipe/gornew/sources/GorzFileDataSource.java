package org.gorpipe.gornew.sources;

import htsjdk.samtools.util.BlockCompressedInputStream;
import org.gorpipe.gornew.api.BooleanColumn;
import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataSource;
import org.gorpipe.gornew.api.DoubleColumn;
import org.gorpipe.gornew.api.IntColumn;
import org.gorpipe.gornew.api.NullBitmap;
import org.gorpipe.gornew.api.Partition;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.RowModel;
import org.gorpipe.gornew.api.RowModels;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.api.SeekableDataSource;
import org.gorpipe.gornew.api.StringColumn;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;

/**
 * Native reader for bgzip-compressed .gorz files. When a .gorz.gori index exists alongside the
 * file, partitions() returns one partition per chromosome using BGZF virtual-file-pointer seeks.
 * Falls back to a single sequential partition when no .gori is present.
 */
public final class GorzFileDataSource implements DataSource, SeekableDataSource {

    private static final int BATCH_SIZE = 1024;

    private final Path path;
    private final Schema schema;
    private final int headerLines;
    private final GoriIndex goriIndex; // null if no .gori companion

    public GorzFileDataSource(Path path) {
        this.path = path;
        NativeSchemaInference.SchemaResult result = inferSchema(path);
        this.schema = result.schema();
        this.headerLines = result.headerLines();
        Path goriPath = path.resolveSibling(path.getFileName() + ".gori");
        this.goriIndex = Files.exists(goriPath) ? GoriIndex.load(goriPath) : null;
    }

    private static NativeSchemaInference.SchemaResult inferSchema(Path path) {
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                new BlockCompressedInputStream(path.toFile()), StandardCharsets.UTF_8))) {
            return NativeSchemaInference.readSchema(r);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read header from " + path, e);
        }
    }

    @Override
    public Schema schema() {
        return schema;
    }

    @Override
    public List<Partition> partitions() {
        if (goriIndex != null) {
            List<Partition> parts = new ArrayList<>(goriIndex.chromosomes().size());
            for (String chr : goriIndex.chromosomes()) {
                long vfp = goriIndex.firstVfpFor(chr);
                parts.add(new SeekPartition(chr, vfp));
            }
            return parts;
        }
        // No .gori: single sequential partition via TsvFileDataSource delegate, which honours
        // whatever model the scan is asked for.
        TsvFileDataSource delegate = new TsvFileDataSource(
                () -> new BufferedReader(new InputStreamReader(
                        new BlockCompressedInputStream(path.toFile()), StandardCharsets.UTF_8)),
                schema, headerLines);
        return delegate.partitions();
    }

    @Override
    public void setRange(String chr, int start, String endChr, int end) {
        // Range pushdown handled per-partition; this marker method is intentionally empty.
    }

    // -----------------------------------------------------------------------
    // SeekPartition — opens a fresh BGZF stream, seeks to the VFP, reads rows
    // for the target chromosome only.
    // -----------------------------------------------------------------------

    private final class SeekPartition implements Partition {
        private final String chr;
        private final long vfp;

        SeekPartition(String chr, long vfp) {
            this.chr = chr;
            this.vfp = vfp;
        }

        @Override
        public Schema schema() {
            return GorzFileDataSource.this.schema;
        }

        @Override
        public CloseableBatchIterator scan(List<String> projection) {
            return scan(projection, RowModels.defaultModel());
        }

        @Override
        public CloseableBatchIterator scan(List<String> projection, RowModel model) {
            try {
                BlockCompressedInputStream bcis = new BlockCompressedInputStream(path.toFile());
                bcis.seek(vfp);
                BufferedReader reader = new BufferedReader(
                        new InputStreamReader(bcis, StandardCharsets.UTF_8));
                // When vfp == 0 the stream is positioned at the start of the file, ahead of the
                // header. Skip every header line — a file written with a "##types:" pragma has
                // two — so the first data read lands on an actual data row.
                int headersToSkip = (vfp == 0) ? headerLines : 0;
                return new SeekBatchIterator(reader, chr, schema, projection, headersToSkip, model);
            } catch (IOException e) {
                throw new UncheckedIOException("Failed to seek into " + path + " for " + chr, e);
            }
        }
    }

    // -----------------------------------------------------------------------
    // SeekBatchIterator — reads tab-separated lines from an already-positioned
    // stream, stopping when the chromosome column changes.
    // -----------------------------------------------------------------------

    private static final class SeekBatchIterator implements CloseableBatchIterator {
        private final BufferedReader reader;
        private final String chr;
        private final int[] indexes;
        private final Schema outSchema;
        private final int splitLen;
        // Per-column reusable buffers — allocated once in the constructor.
        private final String[][] strBufs;
        private final int[][] intBufs;
        private final double[][] dblBufs;
        private final boolean[][] boolBufs;
        private String peeked;
        private boolean closed;

        private final RowModel model;

        SeekBatchIterator(BufferedReader reader, String chr, Schema schema,
                          List<String> projection, int headersToSkip, RowModel model) {
            this.model = model;
            this.reader = reader;
            this.chr = chr;
            if (projection.isEmpty()) {
                this.indexes = new int[schema.size()];
                for (int i = 0; i < indexes.length; i++) indexes[i] = i;
                this.outSchema = schema;
            } else {
                this.indexes = new int[projection.size()];
                for (int i = 0; i < indexes.length; i++) indexes[i] = schema.indexOf(projection.get(i));
                this.outSchema = schema.project(indexes);
            }

            // Compute splitLen once — indexes never change after construction.
            int maxCol = 0;
            for (int idx : indexes) if (idx > maxCol) maxCol = idx;
            this.splitLen = maxCol + 1;

            // Allocate column buffers once; only allocate strBufs for STRING columns.
            int ncols = indexes.length;
            this.strBufs = new String[ncols][];
            this.intBufs = new int[ncols][];
            this.dblBufs = new double[ncols][];
            this.boolBufs = new boolean[ncols][];
            for (int c = 0; c < ncols; c++) {
                switch (outSchema.field(c).type()) {
                    case STRING -> strBufs[c] = new String[BATCH_SIZE];
                    case INT -> intBufs[c] = new int[BATCH_SIZE];
                    case LONG, DOUBLE -> dblBufs[c] = new double[BATCH_SIZE];
                    case BOOLEAN -> boolBufs[c] = new boolean[BATCH_SIZE];
                }
            }

            // Skip header lines when positioned at byte offset 0 (start of file).
            for (int i = 0; i < headersToSkip; i++) readLineRaw();

            // Peek first data line.
            this.peeked = peekNextMatchingLine();
        }

        private String readLineRaw() {
            try {
                return reader.readLine();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        private String peekNextMatchingLine() {
            // Blank lines carry no chromosome; skip them rather than treating one as the
            // end of this chromosome's run.
            String line;
            do {
                line = readLineRaw();
            } while (line != null && line.isEmpty());
            if (line == null) return null;
            int tabIdx = line.indexOf('\t');
            String lineChr = tabIdx < 0 ? line : line.substring(0, tabIdx);
            return chr.equals(lineChr) ? line : null;
        }

        @Override
        public boolean hasNext() {
            return !closed && peeked != null;
        }

        @Override
        public RecordBatch next() {
            if (!hasNext()) throw new NoSuchElementException();
            int ncols = indexes.length;

            NullBitmap[] nulls = new NullBitmap[ncols];
            for (int c = 0; c < ncols; c++) nulls[c] = new NullBitmap(BATCH_SIZE);

            int n = 0;
            while (n < BATCH_SIZE && peeked != null) {
                String line = peeked;
                String[] vals = splitTsv(line, splitLen);
                for (int c = 0; c < ncols; c++) {
                    int idx = indexes[c];
                    String text = idx < vals.length ? vals[idx] : null;
                    if (text == null || text.isEmpty()) {
                        nulls[c].setNull(n);
                    } else {
                        switch (outSchema.field(c).type()) {
                            case STRING -> strBufs[c][n] = text;
                            case INT -> intBufs[c][n] = Integer.parseInt(text);
                            case LONG, DOUBLE -> dblBufs[c][n] = Double.parseDouble(text);
                            case BOOLEAN -> boolBufs[c][n] = Boolean.parseBoolean(text);
                        }
                    }
                }
                n++;
                peeked = peekNextMatchingLine();
            }

            final int count = n;
            List<ColumnVector> cols = new ArrayList<>(ncols);
            for (int c = 0; c < ncols; c++) {
                NullBitmap nb = truncate(nulls[c], count);
                cols.add(switch (outSchema.field(c).type()) {
                    case STRING -> new StringColumn(trimS(strBufs[c], count), nb);
                    case INT -> new IntColumn(trimI(intBufs[c], count), nb);
                    case LONG, DOUBLE -> new DoubleColumn(trimD(dblBufs[c], count), nb);
                    case BOOLEAN -> new BooleanColumn(trimB(boolBufs[c], count), nb);
                });
            }
            return RecordBatch.of(outSchema, cols, count);
        }

        @Override
        public void close() {
            if (closed) return;
            closed = true;
            try { reader.close(); } catch (IOException ignored) {}
        }

        /**
         * Splits a tab-separated line into exactly {@code minCols} fields, padding a ragged row
         * with empty strings instead of running off the end of the line.
         */
        private static String[] splitTsv(String line, int minCols) {
            String[] out = new String[minCols];
            int from = 0;
            int len = line.length();
            for (int c = 0; c < minCols; c++) {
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
            if (n == 0) return new NullBitmap(0);
            NullBitmap o = new NullBitmap(n);
            for (int i = 0; i < n; i++) if (src.isNull(i)) o.setNull(i);
            return o;
        }

        private static String[] trimS(String[] a, int n) { String[] o = new String[n]; System.arraycopy(a, 0, o, 0, n); return o; }
        private static int[] trimI(int[] a, int n) { if (a == null) return new int[n]; int[] o = new int[n]; System.arraycopy(a, 0, o, 0, n); return o; }
        private static double[] trimD(double[] a, int n) { if (a == null) return new double[n]; double[] o = new double[n]; System.arraycopy(a, 0, o, 0, n); return o; }
        private static boolean[] trimB(boolean[] a, int n) { if (a == null) return new boolean[n]; boolean[] o = new boolean[n]; System.arraycopy(a, 0, o, 0, n); return o; }
    }
}
