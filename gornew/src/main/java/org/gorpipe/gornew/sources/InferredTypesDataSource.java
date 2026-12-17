package org.gorpipe.gornew.sources;

import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataSource;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.Field;
import org.gorpipe.gornew.api.Partition;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.RetypedColumn;
import org.gorpipe.gornew.api.RowModel;
import org.gorpipe.gornew.api.RowModels;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.model.gor.RowObj;

import java.util.ArrayList;
import java.util.List;

/**
 * A source that declares no types, with the types the old engine would have inferred for it.
 *
 * The old engine, ahead of any command that needs column types, buffers the first rows and works
 * out each column's type from what it holds: all whole numbers is an integer, then a long, then a
 * double, and anything else text — with an all-empty column an integer. It does this whether or
 * not the source declared anything. gornew does it, by the same rules run through the old
 * engine's own parsers, wherever the types are not the source's own: a plain text file, a GORZ,
 * and a text file whose {@code ##types} line only hints at them.
 *
 * The answer matters beyond speed. An empty cell is 0 to the old engine when read as an integer
 * and NaN when read as a double, so whether a column of numbers is one or the other changes which
 * rows a filter keeps. Nothing about the data changes: a retyped column still holds its text, and
 * is only read differently when something asks for a number.
 */
public final class InferredTypesDataSource implements DataSource {

    private final DataSource inner;

    /** The source read, before its columns were re-typed. */
    public DataSource inner() {
        return inner;
    }
    private final Schema schema;

    private InferredTypesDataSource(DataSource inner, Schema schema) {
        this.inner = inner;
        this.schema = schema;
    }

    /**
     * The source with the named columns' types worked out from its first {@code sampleRows} rows,
     * or the source itself when it declares its types or none change.
     *
     * Only the named columns are looked at — the ones some step reads — and only they are read
     * from the sample, so working out one column's type costs one column's reading.
     */
    public static DataSource of(DataSource source, java.util.Set<String> columns, int sampleRows) {
        if (source.declaresTypes() || source instanceof InferredTypesDataSource) return source;
        Schema declared = source.schema();
        List<String> wanted = new ArrayList<>();
        boolean hinted = false;
        for (int c = 0; c < declared.size(); c++) {
            Field f = declared.field(c);
            // Chrom and Pos are fixed by the format.
            if ((c < 2 && declared.genomicOrdered()) || !columns.contains(f.name())) continue;
            wanted.add(f.name());
            hinted |= f.type() != DataType.STRING;
        }
        if (wanted.isEmpty()) return source;
        // A column a ##types line gave a type is sampled as its text, so that a cell the hint
        // does not fit is looked at rather than failing to read.
        List<String[]> rows = sample(hinted ? asText(source, wanted) : source, wanted, sampleRows);
        List<Field> fields = new ArrayList<>(declared.fields());
        boolean changed = false;
        for (int w = 0; w < wanted.size(); w++) {
            int c = declared.indexOf(wanted.get(w));
            DataType t = infer(rows, w);
            changed |= t != declared.field(c).type();
            fields.set(c, new Field(declared.field(c).name(), t));
        }
        // A hinted source is settled even when the rows agree with its hint, so that the types are
        // known to have been looked at and are not worked out again.
        if (!changed && !hinted) return source;
        return retyped(source, new Schema(fields, declared.genomicOrdered()));
    }

    /**
     * The source with its columns read as the given types: the reader re-typing itself where it
     * can, which costs nothing, and a wrapper reading text as numbers on demand where it cannot.
     */
    public static DataSource retyped(DataSource source, Schema typed) {
        DataSource own = source.withTypes(typed);
        return own != null ? own : new InferredTypesDataSource(source, typed);
    }

    private static DataSource asText(DataSource source, List<String> columns) {
        Schema declared = source.schema();
        List<Field> fields = new ArrayList<>(declared.fields());
        for (String name : columns) {
            int c = declared.indexOf(name);
            fields.set(c, new Field(name, DataType.STRING));
        }
        DataSource text = source.withTypes(new Schema(fields, declared.genomicOrdered()));
        return text != null ? text : source;
    }

    private static List<String[]> sample(DataSource source, List<String> columns, int sampleRows) {
        List<String[]> rows = new ArrayList<>();
        RowModel heap = RowModels.defaultModel();
        for (Partition p : source.partitions()) {
            try (CloseableBatchIterator it = p.scan(columns, heap)) {
                while (rows.size() < sampleRows && it.hasNext()) {
                    try (RecordBatch b = it.next()) {
                        int width = b.schema().size();
                        for (int r = 0; r < b.rowCount() && rows.size() < sampleRows; r++) {
                            String[] row = new String[width];
                            for (int c = 0; c < width; c++) {
                                ColumnVector v = b.column(c);
                                String s = v.isNull(r) ? "" : v.getString(r);
                                row[c] = s == null ? "" : s;
                            }
                            rows.add(row);
                        }
                    }
                }
            }
            if (rows.size() >= sampleRows) break;
        }
        return rows;
    }

    /** The old engine's rules, in its order, through its parsers. */
    static DataType infer(List<String[]> rows, int c) {
        if (all(rows, c, s -> false)) return DataType.INT;           // every cell empty
        if (all(rows, c, InferredTypesDataSource::isInt)) return DataType.INT;
        if (all(rows, c, InferredTypesDataSource::isLong)) return DataType.LONG;
        if (all(rows, c, InferredTypesDataSource::isDouble)) return DataType.DOUBLE;
        return DataType.STRING;
    }

    private static boolean all(List<String[]> rows, int c, java.util.function.Predicate<String> ok) {
        for (String[] row : rows) {
            String s = c < row.length ? row[c] : "";
            if (!s.isEmpty() && !ok.test(s)) return false;
        }
        return true;
    }

    private static boolean isInt(String s) {
        try {
            long d = RowObj.colLong(0, s, new int[]{s.length()});
            if (d > Integer.MAX_VALUE || d < Integer.MIN_VALUE) return false;
            // As the old engine does: colInt as well, since colLong lets NaN through.
            RowObj.colInt(0, s, new int[]{s.length()});
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean isLong(String s) {
        try {
            RowObj.colLong(0, s, new int[]{s.length()});
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean isDouble(String s) {
        try {
            RowObj.colDouble(0, s, new int[]{s.length()});
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    @Override
    public Schema schema() {
        return schema;
    }

    /** Known now — inferred rather than stated, but settled for everything downstream. */
    @Override
    public boolean declaresTypes() {
        return true;
    }

    @Override
    public boolean norContext() {
        return inner.norContext();
    }

    @Override
    public List<Partition> partitions() {
        List<Partition> out = new ArrayList<>();
        for (Partition p : inner.partitions()) out.add(new Retyped(p));
        return out;
    }

    private final class Retyped implements Partition {
        private final Partition inner;

        Retyped(Partition inner) {
            this.inner = inner;
        }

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
            CloseableBatchIterator it = inner.scan(projection, model, batchRows);
            return new CloseableBatchIterator() {
                @Override
                public boolean hasNext() {
                    return it.hasNext();
                }

                @Override
                public RecordBatch next() {
                    RecordBatch b = it.next();
                    Schema in = b.schema();
                    List<Field> fields = new ArrayList<>(in.size());
                    List<ColumnVector> cols = new ArrayList<>(in.size());
                    for (int c = 0; c < in.size(); c++) {
                        Field f = in.field(c);
                        int at = schema.indexOf(f.name());
                        DataType t = at < 0 ? f.type() : schema.field(at).type();
                        fields.add(new Field(f.name(), t));
                        cols.add(t == f.type() ? b.column(c) : new RetypedColumn(b.column(c), t));
                    }
                    return model.derive(new Schema(fields, in.genomicOrdered()), cols, b.rowCount(), b);
                }

                @Override
                public void close() {
                    it.close();
                }
            };
        }
    }
}
