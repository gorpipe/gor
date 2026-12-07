package org.gorpipe.gornew.physical;

import org.gorpipe.gornew.api.*;

import java.util.*;

/**
 * ATMAX and ATMIN: of each bin's rows, the one whose target column is greatest or least, whole —
 * or with group columns, one for each group in the bin. See {@code logical/AtExtrema}.
 *
 * The rows kept are held where they lie: a batch stays open while the cursor is on it, a group's
 * extreme row is in it, or a row of it is waiting to be written, and is closed when the last of
 * those lets it go. Rows are written into the output a column at a time, a run from one batch at
 * a time.
 */
public final class AtExtremaExec implements PhysicalPlan {

    private final PhysicalPlan child;
    /** Positions a bin spans; 0 for a bin a chromosome. */
    private final int binSize;
    /** One bin for the whole input, whatever its chromosomes. */
    private final boolean wholeGenome;
    private final int targetCol;
    private final boolean isMax;
    /** A later row as good as the extreme one takes its place: {@code -last}. */
    private final boolean last;
    /** The target compared as text: {@code -s}. */
    private final boolean asText;
    private final int[] groupCols;
    private final Schema outSchema;

    public AtExtremaExec(PhysicalPlan child, int binSize, int targetCol,
                         boolean isMax, Schema outSchema) {
        this(child, binSize, false, targetCol, isMax, false, false, new int[0], outSchema);
    }

    /**
     * @param binSize     positions a bin spans, or 0 for a bin a chromosome
     * @param wholeGenome one bin for the whole input; {@code binSize} is then ignored
     * @param groupCols   the {@code -gc} columns, or none
     */
    public AtExtremaExec(PhysicalPlan child, int binSize, boolean wholeGenome, int targetCol,
                         boolean isMax, boolean last, boolean asText, int[] groupCols, Schema outSchema) {
        this.child = child;
        this.binSize = binSize;
        this.wholeGenome = wholeGenome;
        this.targetCol = targetCol;
        this.isMax = isMax;
        this.last = last;
        this.asText = asText;
        this.groupCols = groupCols.clone();
        this.outSchema = outSchema;
    }

    @Override public Schema schema()                { return outSchema; }
    @Override public List<PhysicalPlan> children() { return List.of(child); }
    @Override public long rowsOut()                { return 0; }
    @Override public String toString()             { return (isMax ? "AtMaxExec" : "AtMinExec"); }

    @Override
    public CloseableBatchIterator execute(ExecutionContext ctx) {
        return new AtIt(child.execute(ctx), ctx.rowModel(), ctx.defaultBatchSize());
    }

    /** A row kept: where it lies, and its target value. */
    private static final class Held {
        RecordBatch batch;
        int row;
        double number;
        String text;
        /** The row's text after Pos, made once when the bin's rows are sorted. */
        String rest;
    }

    /**
     * A group's identity, as GROUP keeps it (see {@code GroupWindowExec}): a probe points at a
     * row and is hashed and compared where its values lie, and a key owning its values is built
     * only when the group is new — which, where most rows are a group of their own, is still once
     * per row rather than once per row and lookup.
     */
    private static final class Key {
        final String[] values;
        private int hash;
        private RecordBatch batch;
        private int row;
        private int[] cols;
        private org.gorpipe.gornew.api.kernels.KeyKernel kernel;

        Key(int n) {
            this.values = new String[n];
        }

        void probe(RecordBatch batch, int row, int[] cols, org.gorpipe.gornew.api.kernels.KeyKernel kernel) {
            this.batch = batch;
            this.row = row;
            this.cols = cols;
            this.kernel = kernel;
            this.hash = kernel.hashRow(batch, row, cols);
        }

        Key materialize() {
            Key k = new Key(values.length);
            for (int i = 0; i < cols.length; i++) {
                ColumnVector v = batch.column(cols[i]);
                k.values[i] = v.isNull(row) ? "" : v.getString(row);
            }
            k.hash = hash;
            return k;
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof Key k)) return false;
            if (batch != null) return kernel.rowMatches(batch, row, cols, k.values);
            if (k.batch != null) return k.kernel.rowMatches(k.batch, k.row, k.cols, values);
            return Arrays.equals(values, k.values);
        }

        @Override
        public int hashCode() {
            return hash;
        }
    }

    private final class AtIt implements CloseableBatchIterator {
        /** Rows per output batch: the query's batch size. */
        private final int batchRows;
        private final CloseableBatchIterator src;
        private final RowModel model;
        private final DataType[] types = BatchCopy.typesOf(outSchema);
        private final org.gorpipe.gornew.api.kernels.CopyKernel copy;
        /** How many holders each open batch has; closed when that drops to none. */
        private final IdentityHashMap<RecordBatch, int[]> holders = new IdentityHashMap<>();

        private RecordBatch curBatch;
        private int curRow;
        /** The bin being read: its chromosome and number, and its extreme row per group. */
        private boolean inBin;
        private String binChr;
        private int bin;
        private final Map<Key, Held> groups = new HashMap<>();
        /** Points at the row under the cursor, to look its group up without building its key. */
        private final Key probe = new Key(groupCols.length);
        /** The key of a run without group columns: every row is in the one group. */
        private final Key whole = new Key(0);
        private final org.gorpipe.gornew.api.kernels.KeyKernel keys;
        /** Extreme rows of closed bins, in output order, waiting to be written. */
        private final ArrayDeque<Held> toWrite = new ArrayDeque<>();
        private final int[] picks;
        private RecordBatch pending;
        private boolean srcDone;

        AtIt(CloseableBatchIterator src, RowModel model, int batchRows) {
            this.batchRows = batchRows;
            this.src = src;
            this.model = model;
            this.copy = model.kernel(org.gorpipe.gornew.api.kernels.CopyKernel.class).orElse(null);
            this.keys = model.kernel(org.gorpipe.gornew.api.kernels.KeyKernel.class)
                    .orElseGet(org.gorpipe.gornew.api.kernels.Kernels::genericKeys);
            this.picks = new int[batchRows];
            loadNextBatch();
        }

        private void hold(RecordBatch b) {
            holders.computeIfAbsent(b, k -> new int[1])[0]++;
        }

        private void release(RecordBatch b) {
            if (b == null) return;
            int[] n = holders.get(b);
            if (n != null && --n[0] == 0) {
                holders.remove(b);
                b.close();
            }
        }

        private void loadNextBatch() {
            RecordBatch done = curBatch;
            curBatch = src.hasNext() ? src.next() : null;
            curRow = 0;
            if (curBatch != null) hold(curBatch);
            release(done);
        }

        private void advance() {
            curRow++;
            if (curBatch != null && curRow >= curBatch.rowCount()) loadNextBatch();
        }

        private boolean hasRow() { return curBatch != null && curRow < curBatch.rowCount(); }

        @Override
        public boolean hasNext() { buildIfNeeded(); return pending != null; }

        @Override
        public RecordBatch next() {
            if (!hasNext()) throw new NoSuchElementException();
            RecordBatch b = pending; pending = null; return b;
        }

        @Override
        public void close() {
            curBatch = null;
            groups.clear();
            toWrite.clear();
            for (RecordBatch b : holders.keySet()) b.close();
            holders.clear();
            src.close();
        }

        private void buildIfNeeded() {
            if (pending != null) return;
            while (toWrite.size() < batchRows && !srcDone) {
                if (!hasRow()) {
                    closeBin();
                    srcDone = true;
                    break;
                }
                String chr = chrAt();
                int pos = curBatch.column(1).getInt(curRow);
                // Positions count from 1: a bin of size n holds positions s+1 to s+n.
                int rowBin = binSize > 0 ? (pos - 1) / binSize : 0;
                if (inBin && !wholeGenome && (rowBin != bin || !chr.equals(binChr))) {
                    closeBin();
                    continue;
                }
                if (!inBin) {
                    inBin = true;
                    binChr = chr;
                    bin = rowBin;
                }
                take();
                advance();
            }
            if (toWrite.isEmpty()) return;
            write();
        }

        /** Makes the row under the cursor its group's extreme, if it is the first or better. */
        private void take() {
            Key key = whole;
            if (groupCols.length > 0) {
                probe.probe(curBatch, curRow, groupCols, keys);
                key = probe;
            }
            Held h = groups.get(key);
            if (h == null) {
                h = new Held();
                groups.put(key == probe ? probe.materialize() : whole, h);
                keep(h);
                return;
            }
            if (asText) {
                int c = textAt().compareTo(h.text);
                if (isMax ? (last ? c >= 0 : c > 0) : (last ? c <= 0 : c < 0)) keep(h);
            } else {
                double v = numberAt();
                // An empty cell is NaN, which is never better and which nothing beats: a group
                // whose first row is empty keeps that row, as in old gorpipe.
                if (isMax ? (last ? v >= h.number : v > h.number) : (last ? v <= h.number : v < h.number)) {
                    keep(h);
                }
            }
        }

        private void keep(Held h) {
            RecordBatch before = h.batch;
            h.batch = curBatch;
            h.row = curRow;
            hold(curBatch);
            release(before);
            if (asText) h.text = textAt();
            else h.number = numberAt();
        }

        /** Hands the bin's extreme rows on to be written, in order, and starts afresh. */
        private void closeBin() {
            if (!inBin) return;
            inBin = false;
            if (groups.size() == 1) {
                toWrite.add(groups.values().iterator().next());
            } else {
                List<Held> rows = new ArrayList<>(groups.values());
                rows.sort(this::compareRows);
                toWrite.addAll(rows);
            }
            groups.clear();
        }

        /** Writes up to a batch of the rows waiting, a run from one input batch at a time. */
        private void write() {
            int n = Math.min(batchRows, toWrite.size());
            try (RowModel.BatchBuilder builder = model.newBuilder(outSchema, batchRows)) {
                int done = 0;
                while (done < n) {
                    RecordBatch from = toWrite.peek().batch;
                    int count = 0;
                    while (done + count < n && toWrite.peek().batch == from) {
                        picks[count++] = toWrite.poll().row;
                    }
                    // The same batch is passed as the second so that a model copying a stretch
                    // whole, which wants both sides, takes it.
                    BatchCopy.copyPicked(builder, types, from, from, picks, count, done, false, copy);
                    for (int i = 0; i < count; i++) release(from);
                    done += count;
                }
                pending = builder.build(n);
            }
        }

        /** The chromosome of the row under the cursor, read again only where it changes. */
        private String lastChr;
        private RecordBatch lastChrBatch;

        private String chrAt() {
            ColumnVector chrs = curBatch.column(0);
            if (curBatch != lastChrBatch || curRow == 0
                    || chrs.compareString(curRow, chrs, curRow - 1) != 0) {
                lastChr = chrs.getString(curRow);
                lastChrBatch = curBatch;
            }
            return lastChr;
        }

        /**
         * Old gorpipe's row order: chromosome, position, then the rest of the row as text. A bin
         * other than the whole genome's is on one chromosome, so that is compared only there.
         */
        private int compareRows(Held a, Held b) {
            int c = wholeGenome
                    ? a.batch.column(0).getString(a.row).compareTo(b.batch.column(0).getString(b.row)) : 0;
            if (c != 0) return c;
            c = Integer.compare(a.batch.column(1).getInt(a.row), b.batch.column(1).getInt(b.row));
            if (c != 0) return c;
            return rest(a).compareTo(rest(b));
        }

        private static String rest(Held h) {
            if (h.rest != null) return h.rest;
            StringBuilder sb = new StringBuilder();
            int n = h.batch.schema().size();
            for (int c = 2; c < n; c++) {
                if (c > 2) sb.append('\t');
                sb.append(text(h.batch, c, h.row));
            }
            return h.rest = sb.toString();
        }

        private static String text(RecordBatch b, int col, int row) {
            ColumnVector v = b.column(col);
            if (v.isNull(row)) return "";
            String s = v.getString(row);
            return s == null ? "" : s;
        }

        private String textAt() {
            return text(curBatch, targetCol, curRow);
        }

        /**
         * The target value of the row under the cursor, as old gorpipe's ATMAX and ATMIN read it:
         * a number, NaN for an empty cell, and an error for text that is not a number — old
         * gorpipe compares text only when told to with -s.
         */
        private double numberAt() {
            ColumnVector v = curBatch.column(targetCol);
            if (v.isNull(curRow)) return Double.NaN;
            DataType type = curBatch.schema().field(targetCol).type();
            if (type == DataType.INT || type == DataType.LONG || type == DataType.DOUBLE) {
                return v.getDouble(curRow);
            }
            String text = v.getString(curRow).trim();
            if (text.isEmpty()) return Double.NaN;
            try {
                return Double.parseDouble(text);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException((isMax ? "ATMAX" : "ATMIN") + ": '" + text
                        + "' in column " + curBatch.schema().field(targetCol).name()
                        + " is not a number; use -s to compare as text");
            }
        }
    }
}
