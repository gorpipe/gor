package org.gorpipe.gornew.adapters;

import org.gorpipe.gor.model.GenomicIterator;
import org.gorpipe.gor.model.Row;
import org.gorpipe.gornew.api.BooleanColumn;
import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataSource;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.DoubleColumn;
import org.gorpipe.gornew.api.Field;
import org.gorpipe.gornew.api.IntColumn;
import org.gorpipe.gornew.api.NullBitmap;
import org.gorpipe.gornew.api.Partition;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.api.StringColumn;
import org.gorpipe.gornew.api.SupportsFilterPushdown;
import org.gorpipe.gornew.api.SupportsLimitPushdown;
import org.gorpipe.gornew.api.SupportsProjectionPushdown;
import org.gorpipe.gornew.api.SupportsRangePushdown;

import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;

public final class OldGenomicIteratorDataSource
        implements DataSource, SupportsFilterPushdown, SupportsLimitPushdown, SupportsProjectionPushdown,
        SupportsRangePushdown {


    private final String path;
    private final GenomicIterator iterator;
    private final Schema schema;
    private boolean consumed = false;
    private String boundChrom;
    private int boundStop = Integer.MAX_VALUE;

    public OldGenomicIteratorDataSource(String path, GenomicIterator iterator) {
        this.path = path;
        this.iterator = iterator;
        this.schema = buildSchema(iterator);
    }

    private static Schema buildSchema(GenomicIterator it) {
        String header = it.getHeader();
        String[] names = header == null ? new String[0] : header.split("\t");
        String[] types = it.getTypes();
        List<Field> fields = new ArrayList<>(names.length);
        for (int i = 0; i < names.length; i++) {
            DataType t = DataType.STRING;
            if (types != null && i < types.length && types[i] != null) {
                t = switch (types[i].toUpperCase()) {
                    case "I", "INT", "INTEGER" -> DataType.INT;
                    case "L", "LONG" -> DataType.LONG;
                    case "D", "F", "DOUBLE", "FLOAT" -> DataType.DOUBLE;
                    case "B", "BOOL", "BOOLEAN" -> DataType.BOOLEAN;
                    default -> DataType.STRING;
                };
            } else if (i == 1 && names[i].equalsIgnoreCase("pos")) {
                // GOR convention: the Pos column (second column in ordered files) is INT.
                t = DataType.INT;
            }
            fields.add(new Field(names[i], t));
        }
        boolean ordered = names.length >= 2
                && (names[0].equalsIgnoreCase("chrom") || names[0].equalsIgnoreCase("chr"))
                && names[1].equalsIgnoreCase("pos");
        return new Schema(fields, ordered);
    }

    @Override
    public Schema schema() {
        return schema;
    }

    @Override
    public List<Partition> partitions() {
        return List.of(new SinglePartition());
    }

    @Override
    public boolean pushFilter(String gorWhereExpr) {
        return iterator.pushdownFilter(gorWhereExpr);
    }

    @Override
    public boolean pushLimit(long n) {
        return iterator.pushdownTop((int) Math.min(n, Integer.MAX_VALUE));
    }

    @Override
    public boolean pushProjection(String[] columns) {
        return iterator.pushdownSelect(columns);
    }

    /**
     * Seeks the iterator and returns itself as the range's view.
     *
     * Unlike the native readers this adapter is not a description of a file but a wrapper around
     * one live iterator, which can be read once and seeked in place. There is nothing to make a
     * second view of, so the range applies to this source — which is safe exactly because a
     * consumed source is never handed out again.
     */
    @Override
    public DataSource withRange(String chrom, int start, int stop) {
        if (consumed) return null;
        this.boundChrom = chrom;
        // A source that cannot seek is treated as empty rather than as a full scan.
        this.boundStop = iterator.seek(chrom, start) ? stop : -1;
        return this;
    }

    private final class SinglePartition implements Partition {
        @Override
        public Schema schema() {
            return schema;
        }

        @Override
        public CloseableBatchIterator scan(List<String> projection) {
            return scan(projection, org.gorpipe.gornew.api.RowModels.defaultModel());
        }

        @Override
        public CloseableBatchIterator scan(List<String> projection,
                                           org.gorpipe.gornew.api.RowModel model) {
            return scan(projection, model, org.gorpipe.gornew.api.Batches.rows());
        }

        @Override
        public CloseableBatchIterator scan(List<String> projection,
                                           org.gorpipe.gornew.api.RowModel model, int batchRows) {
            if (consumed) {
                throw new IllegalStateException("DataSource already consumed: " + path);
            }
            consumed = true;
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
                    if (indexes[i] < 0) {
                        throw new IllegalArgumentException("Unknown column '" + projection.get(i) + "'");
                    }
                }
                outSchema = schema.project(indexes);
            }
            return new BatchIt(indexes, outSchema, batchRows, model);
        }
    }

    private final class BatchIt implements CloseableBatchIterator {
        private final int[] indexes;
        private final Schema outSchema;
        private final int batchSize;
        private boolean closed = false;
        private boolean exhausted = false;
        private Row peeked;

        private final org.gorpipe.gornew.api.RowModel model;

        BatchIt(int[] indexes, Schema outSchema, int batchSize,
                org.gorpipe.gornew.api.RowModel model) {
            this.indexes = indexes;
            this.outSchema = outSchema;
            this.batchSize = batchSize;
            this.model = model;
        }

        private boolean fetchNext() {
            if (exhausted || closed) return false;
            if (peeked != null) return true;
            if (!iterator.hasNext()) { exhausted = true; return false; }
            Row r = iterator.next();
            if (boundChrom != null) {
                if (boundStop < 0 || !boundChrom.equals(r.chr) || r.pos > boundStop) {
                    exhausted = true;
                    return false;
                }
            }
            peeked = r;
            return true;
        }

        private Row takeNext() {
            if (!fetchNext()) throw new NoSuchElementException();
            Row r = peeked;
            peeked = null;
            return r;
        }

        @Override
        public boolean hasNext() {
            return fetchNext();
        }

        @Override
        public RecordBatch next() {
            if (!hasNext()) throw new NoSuchElementException();
            int ncols = indexes.length;
            Object[] builders = new Object[ncols];
            NullBitmap[] nulls = new NullBitmap[ncols];
            DataType[] types = new DataType[ncols];
            for (int c = 0; c < ncols; c++) {
                types[c] = outSchema.field(c).type();
                nulls[c] = new NullBitmap(batchSize);
                builders[c] = switch (types[c]) {
                    case STRING -> new String[batchSize];
                    case INT -> new int[batchSize];
                    case LONG, DOUBLE -> new double[batchSize];
                    case BOOLEAN -> new boolean[batchSize];
                };
            }

            int n = 0;
            while (n < batchSize && fetchNext()) {
                Row row = takeNext();
                for (int c = 0; c < ncols; c++) {
                    int srcCol = indexes[c];
                    if (srcCol == 0) {
                        // Chrom comes off the Row directly and is never null.
                        if (types[c] == DataType.STRING) ((String[]) builders[c])[n] = row.chr;
                        else nulls[c].setNull(n);
                        continue;
                    }
                    if (srcCol == 1) {
                        switch (types[c]) {
                            case STRING -> ((String[]) builders[c])[n] = Integer.toString(row.pos);
                            case INT -> ((int[]) builders[c])[n] = row.pos;
                            case LONG, DOUBLE -> ((double[]) builders[c])[n] = row.pos;
                            case BOOLEAN -> nulls[c].setNull(n);
                        }
                        continue;
                    }
                    // An empty cell is a null, the same way the native TsvFileDataSource reads it.
                    // Without this, a declared numeric column with a blank value threw
                    // NumberFormatException mid-scan and the two readers disagreed.
                    CharSequence cs = row.colAsString(srcCol);
                    String text = cs == null ? null : cs.toString();
                    if (text == null || text.isEmpty()) {
                        nulls[c].setNull(n);
                        continue;
                    }
                    switch (types[c]) {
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
                NullBitmap nb = n == batchSize ? nulls[c] : truncateBitmap(nulls[c], n);
                cols.add(switch (types[c]) {
                    case STRING -> new StringColumn(copyStrings((String[]) builders[c], n), nb);
                    case INT -> new IntColumn(copyInts((int[]) builders[c], n), nb);
                    case LONG, DOUBLE -> new DoubleColumn(copyDoubles((double[]) builders[c], n), nb);
                    case BOOLEAN -> new BooleanColumn(copyBools((boolean[]) builders[c], n), nb);
                });
            }
            return model.wrap(outSchema, cols, n);
        }

        @Override
        public void close() {
            if (!closed) {
                closed = true;
                iterator.close();
            }
        }

        private NullBitmap truncateBitmap(NullBitmap src, int size) {
            NullBitmap out = new NullBitmap(size);
            for (int i = 0; i < size; i++) if (src.isNull(i)) out.setNull(i);
            return out;
        }

        private String[] copyStrings(String[] src, int n) {
            if (n == src.length) return src;
            String[] out = new String[n];
            System.arraycopy(src, 0, out, 0, n);
            return out;
        }

        private int[] copyInts(int[] src, int n) {
            if (n == src.length) return src;
            int[] out = new int[n];
            System.arraycopy(src, 0, out, 0, n);
            return out;
        }

        private double[] copyDoubles(double[] src, int n) {
            if (n == src.length) return src;
            double[] out = new double[n];
            System.arraycopy(src, 0, out, 0, n);
            return out;
        }

        private boolean[] copyBools(boolean[] src, int n) {
            if (n == src.length) return src;
            boolean[] out = new boolean[n];
            System.arraycopy(src, 0, out, 0, n);
            return out;
        }
    }
}
