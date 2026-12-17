package org.gorpipe.gornew.adapters;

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
import org.gorpipe.gornew.api.SupportsRangePushdown;

import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;

/**
 * Wraps a DataSource to expose only rows within (chrom, start..stop). Pushes the
 * range down to the inner source when supported (via SupportsRangePushdown), and
 * always applies row-level filtering with early termination based on (chrom, pos)
 * genomic ordering — once a row outside the bound is seen, the partition stops.
 */
public final class RangeBoundedDataSource implements DataSource {

    private final DataSource inner;
    private final String chrom;
    private final int start;
    private final int stop;
    private final int chrIdx;
    private final int posIdx;

    public RangeBoundedDataSource(DataSource source, String chrom, int start, int stop) {
        this.chrom = chrom;
        this.start = start;
        this.stop = stop;
        Schema s = source.schema();
        if (s.size() < 2) {
            throw new IllegalArgumentException("-p requires a genomic-ordered source with chrom and pos columns");
        }
        this.chrIdx = 0;
        this.posIdx = 1;
        // A source that can seek hands back a view of itself for the range; it is not changed by
        // being asked, so the same source can serve another range at the same time.
        DataSource ranged = null;
        if (source instanceof SupportsRangePushdown rp) {
            ranged = rp.withRange(chrom, start, stop);
        }
        this.inner = ranged != null ? ranged : source;
    }

    @Override
    public Schema schema() {
        return inner.schema();
    }

    @Override
    public boolean declaresTypes() {
        return inner.declaresTypes();
    }

    @Override
    public boolean norContext() {
        return inner.norContext();
    }

    @Override
    public List<Partition> partitions() {
        List<Partition> in = inner.partitions();
        List<Partition> out = new ArrayList<>(in.size());
        for (Partition p : in) out.add(new BoundedPartition(p));
        return out;
    }

    private final class BoundedPartition implements Partition {
        private final Partition inner;

        BoundedPartition(Partition inner) {
            this.inner = inner;
        }

        @Override
        public Schema schema() {
            return inner.schema();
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
            // The range filter reads Chrom and Pos, so they have to be in the batch even when the
            // caller did not ask for them. Append the missing ones, filter, then drop them again.
            List<String> effective = withChromAndPos(projection);
            int chrPos = projectionLookup(effective, chrIdx);
            int posPos = projectionLookup(effective, posIdx);
            if (chrPos < 0 || posPos < 0) {
                throw new IllegalStateException("-p needs " + inner.schema().field(chrIdx).name()
                        + " and " + inner.schema().field(posIdx).name() + " in the scan; got " + effective);
            }
            CloseableBatchIterator it = new BoundedIterator(inner.scan(effective, model, batchRows), chrPos, posPos, model);
            return effective.size() == projection.size() ? it : new TrimmingIterator(it, projection.size(), model);
        }
    }

    /**
     * Returns the projection with Chrom and Pos appended if absent. An empty projection already
     * means "every column", so it is returned unchanged.
     */
    private List<String> withChromAndPos(List<String> projection) {
        if (projection.isEmpty()) return projection;
        Schema s = inner.schema();
        List<String> out = new ArrayList<>(projection);
        for (int sourceIdx : new int[]{chrIdx, posIdx}) {
            if (projectionLookup(out, sourceIdx) < 0) out.add(s.field(sourceIdx).name());
        }
        return out.size() == projection.size() ? projection : out;
    }

    private int projectionLookup(List<String> projection, int sourceIdx) {
        if (projection.isEmpty()) return sourceIdx;
        Schema s = inner.schema();
        String name = s.field(sourceIdx).name();
        for (int i = 0; i < projection.size(); i++) {
            if (projection.get(i).equalsIgnoreCase(name)) return i;
        }
        return -1;
    }

    /** Drops the columns appended purely so the range filter could see Chrom and Pos. */
    private static final class TrimmingIterator implements CloseableBatchIterator {
        private final CloseableBatchIterator inner;
        private final int keep;

        private final org.gorpipe.gornew.api.RowModel model;

        TrimmingIterator(CloseableBatchIterator inner, int keep,
                         org.gorpipe.gornew.api.RowModel model) {
            this.inner = inner;
            this.keep = keep;
            this.model = model;
        }

        @Override
        public boolean hasNext() {
            return inner.hasNext();
        }

        @Override
        public RecordBatch next() {
            RecordBatch b = inner.next();
            int[] cols = new int[keep];
            for (int i = 0; i < keep; i++) cols[i] = i;
            // Shares the input's vectors, so it keeps the input alive and releases it on close.
            return model.derive(b.schema().project(cols), b.columns().subList(0, keep), b.rowCount(), b);
        }

        @Override
        public void close() {
            inner.close();
        }
    }

    private final class BoundedIterator implements CloseableBatchIterator {
        private final CloseableBatchIterator inner;
        private final int chrCol;
        private final int posCol;
        private RecordBatch pending;
        private boolean done = false;
        private boolean sawTarget = false;

        private final org.gorpipe.gornew.api.RowModel model;

        BoundedIterator(CloseableBatchIterator inner, int chrCol, int posCol,
                        org.gorpipe.gornew.api.RowModel model) {
            this.inner = inner;
            this.chrCol = chrCol;
            this.posCol = posCol;
            this.model = model;
        }

        @Override
        public boolean hasNext() {
            advance();
            return pending != null;
        }

        @Override
        public RecordBatch next() {
            advance();
            if (pending == null) throw new NoSuchElementException();
            RecordBatch r = pending;
            pending = null;
            return r;
        }

        private void advance() {
            if (done || pending != null) return;
            while (inner.hasNext()) {
                RecordBatch b = inner.next();
                RecordBatch filtered = filter(b);
                if (filtered != b) b.close();
                if (filtered != null && filtered.rowCount() > 0) {
                    pending = filtered;
                    return;
                }
                // Nothing survived. The batch still has to be released, including when the filter
                // handed back the input untouched — which is what an empty batch does, and which
                // a source that seeks produces at the end of a range.
                if (filtered != null && filtered == b) filtered.close();
                if (done) return;
            }
            done = true;
        }

        private RecordBatch filter(RecordBatch b) {
            int n = b.rowCount();
            if (n == 0) return b;
            ColumnVector chrCv = b.column(chrCol);
            ColumnVector posCv = b.column(posCol);
            boolean[] keep = new boolean[n];
            int kept = 0;
            int last = n;
            for (int r = 0; r < n; r++) {
                String chr = chrCv.getString(r);
                int pos = posCv.getInt(r);
                if (chr != null && !chrom.equals(chr)) {
                    if (sawTarget) {
                        // Genomic order: target chromosome is done, stop scanning.
                        last = r;
                        done = true;
                        break;
                    }
                    continue;
                }
                sawTarget = true;
                if (pos > stop) {
                    last = r;
                    done = true;
                    break;
                }
                if (pos < start) continue;
                keep[r] = true;
                kept++;
            }
            if (kept == n && last == n) return b;
            if (kept == 0) return null;
            return projectKeep(b, keep, kept, last, model);
        }

        @Override
        public void close() {
            inner.close();
        }
    }

    private RecordBatch projectKeep(RecordBatch b, boolean[] keep, int kept, int limit,
                                    org.gorpipe.gornew.api.RowModel model) {
        Schema s = b.schema();
        int ncols = s.size();
        List<ColumnVector> out = new ArrayList<>(ncols);
        for (int c = 0; c < ncols; c++) {
            ColumnVector src = b.column(c);
            DataType t = s.field(c).type();
            NullBitmap nulls = new NullBitmap(kept);
            int w = 0;
            switch (t) {
                case STRING -> {
                    String[] arr = new String[kept];
                    for (int r = 0; r < limit; r++) if (keep[r]) {
                        if (src.isNull(r)) nulls.setNull(w);
                        else arr[w] = src.getString(r);
                        w++;
                    }
                    out.add(new StringColumn(arr, nulls));
                }
                case INT -> {
                    int[] arr = new int[kept];
                    for (int r = 0; r < limit; r++) if (keep[r]) {
                        if (src.isNull(r)) nulls.setNull(w);
                        else arr[w] = src.getInt(r);
                        w++;
                    }
                    out.add(new IntColumn(arr, nulls));
                }
                case LONG, DOUBLE -> {
                    double[] arr = new double[kept];
                    for (int r = 0; r < limit; r++) if (keep[r]) {
                        if (src.isNull(r)) nulls.setNull(w);
                        else arr[w] = src.getDouble(r);
                        w++;
                    }
                    out.add(new DoubleColumn(arr, nulls));
                }
                case BOOLEAN -> {
                    boolean[] arr = new boolean[kept];
                    for (int r = 0; r < limit; r++) if (keep[r]) {
                        if (src.isNull(r)) nulls.setNull(w);
                        else arr[w] = src.getBoolean(r);
                        w++;
                    }
                    out.add(new BooleanColumn(arr, nulls));
                }
            }
        }
        return model.wrap(s, out, kept);
    }
}
