package org.gorpipe.gornew.sources;

import org.gorpipe.gornew.api.Batches;
import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.DataSource;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.Field;
import org.gorpipe.gornew.api.Partition;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.RowModel;
import org.gorpipe.gornew.api.RowModels;
import org.gorpipe.gornew.api.Schema;

import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;

/**
 * Rows made up rather than read: the sources {@code gorrows} and {@code norrows}, as old gorpipe
 * has them.
 *
 * {@code gorrows -p chr:start-stop [-step n] [-segment s]} gives a row for every {@code step}th
 * position from start up to, not including, stop: {@code chrom, pos}, or with a segment
 * {@code chrom, bpStart, bpStop} where bpStop is bpStart plus the segment.
 *
 * {@code norrows n [-offset o] [-step s]} gives n rows of one column, {@code RowNum}: o, o+s, ...
 */
public final class CountingRowsDataSource implements DataSource {

    private final Schema schema;
    private final String chrom;
    private final long first;
    private final long count;
    private final int step;
    /** Segment length for gorrows -segment; -1 for none. */
    private final int segment;

    private CountingRowsDataSource(Schema schema, String chrom, long first, long count, int step, int segment) {
        this.schema = schema;
        this.chrom = chrom;
        this.first = first;
        this.count = count;
        this.step = step;
        this.segment = segment;
    }

    /** gorrows: positions start, start+step, ... below stop on chrom. */
    public static CountingRowsDataSource gorrows(String chrom, int start, int stop, int step, int segment) {
        List<Field> fields = new ArrayList<>();
        fields.add(new Field("chrom", DataType.STRING));
        if (segment > 0) {
            fields.add(new Field("bpStart", DataType.INT));
            fields.add(new Field("bpStop", DataType.INT));
        } else {
            fields.add(new Field("pos", DataType.INT));
        }
        long count = stop > start ? ((long) stop - start + step - 1) / step : 0;
        return new CountingRowsDataSource(Schema.ordered(fields), chrom, start, count, step, segment);
    }

    /** norrows: n rows numbered offset, offset+step, ... */
    public static CountingRowsDataSource norrows(int n, int offset, int step) {
        Schema s = new Schema(List.of(new Field("RowNum", DataType.INT)), false);
        return new CountingRowsDataSource(s, null, offset, Math.max(0, n), step, -1);
    }

    @Override
    public Schema schema() {
        return schema;
    }

    @Override
    public boolean declaresTypes() {
        return true;
    }

    /** norrows is a NOR source; gorrows is not. */
    @Override
    public boolean norContext() {
        return chrom == null;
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
                return scan(projection, RowModels.defaultModel());
            }

            @Override
            public CloseableBatchIterator scan(List<String> projection, RowModel model) {
                return scan(projection, model, Batches.rows());
            }

            @Override
            public CloseableBatchIterator scan(List<String> projection, RowModel model, int batchRows) {
                return rows(projection, model, Math.max(1, batchRows));
            }
        });
    }

    private CloseableBatchIterator rows(List<String> projection, RowModel model, int batchRows) {
        int[] cols;
        if (projection == null || projection.isEmpty()) {
            cols = new int[schema.size()];
            for (int i = 0; i < cols.length; i++) cols[i] = i;
        } else {
            cols = new int[projection.size()];
            for (int i = 0; i < cols.length; i++) {
                cols[i] = schema.indexOf(projection.get(i));
                if (cols[i] < 0) throw new IllegalArgumentException("Unknown column '" + projection.get(i) + "'");
            }
        }
        Schema out = schema.project(cols);
        boolean gor = chrom != null;
        return new CloseableBatchIterator() {
            long done = 0;

            @Override
            public boolean hasNext() {
                return done < count;
            }

            @Override
            public RecordBatch next() {
                if (!hasNext()) throw new NoSuchElementException();
                int n = (int) Math.min(batchRows, count - done);
                try (RowModel.BatchBuilder b = model.newBuilder(out, n)) {
                    for (int r = 0; r < n; r++) {
                        long v = first + (done + r) * step;
                        for (int c = 0; c < cols.length; c++) {
                            if (!gor) b.setInt(c, r, (int) v);
                            else if (cols[c] == 0) b.setString(c, r, chrom);
                            else if (cols[c] == 1) b.setInt(c, r, (int) v);
                            else b.setInt(c, r, (int) (v + segment));
                        }
                    }
                    done += n;
                    return b.build(n);
                }
            }

            @Override
            public void close() {}
        };
    }
}
