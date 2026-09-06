package org.gorpipe.gornew.physical;

import org.gorpipe.gornew.api.*;

import java.util.*;

public final class AtExtremaExec implements PhysicalPlan {
    private static final int OUT_BATCH_SIZE = 1024;

    private final PhysicalPlan child;
    private final int binSize;
    private final int targetCol;
    private final boolean isMax;
    private final Schema outSchema;

    public AtExtremaExec(PhysicalPlan child, int binSize, int targetCol,
                         boolean isMax, Schema outSchema) {
        this.child     = child;
        this.binSize   = binSize;
        this.targetCol = targetCol;
        this.isMax     = isMax;
        this.outSchema = outSchema;
    }

    @Override public Schema schema()                { return outSchema; }
    @Override public List<PhysicalPlan> children() { return List.of(child); }
    @Override public long rowsOut()                { return 0; }
    @Override public String toString()             { return (isMax ? "AtMaxExec" : "AtMinExec"); }

    @Override
    public CloseableBatchIterator execute(ExecutionContext ctx) {
        return new AtIt(child.execute(ctx), ctx.rowModel());
    }

    private final class AtIt implements CloseableBatchIterator {
        private final CloseableBatchIterator src;
        private final org.gorpipe.gornew.api.RowModel model;
        private final List<String[]> windowBuf = new ArrayList<>();
        private String windowChr = null;
        private int windowBin   = -1;
        private String extremeVal = null;

        private final Queue<String[]> outQueue = new ArrayDeque<>();
        private RecordBatch pending = null;
        private boolean exhausted = false;

        private RecordBatch curBatch = null;
        private int curRow = 0;

        AtIt(CloseableBatchIterator src, org.gorpipe.gornew.api.RowModel model) {
            this.src = src;
            this.model = model;
            loadNextBatch();
        }

        private void loadNextBatch() {
            // Rows are copied into String[] as they are read, so the batch just finished is done.
            if (curBatch != null) curBatch.close();
            curBatch = src.hasNext() ? src.next() : null;
            curRow = 0;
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

        @Override public void close() {
            if (curBatch != null) {
                curBatch.close();
                curBatch = null;
            }
            src.close();
        }

        private void buildIfNeeded() {
            if (pending != null || exhausted) return;
            int nc = outSchema.size();
            List<String[]> outRows = new ArrayList<>(OUT_BATCH_SIZE);

            while (outRows.size() < OUT_BATCH_SIZE) {
                // Drain outQueue first
                while (!outQueue.isEmpty() && outRows.size() < OUT_BATCH_SIZE) {
                    outRows.add(outQueue.poll());
                }
                if (outRows.size() >= OUT_BATCH_SIZE) break;

                if (!hasRow()) {
                    flushWindow();
                    while (!outQueue.isEmpty() && outRows.size() < OUT_BATCH_SIZE) {
                        outRows.add(outQueue.poll());
                    }
                    exhausted = true;
                    break;
                }

                String chr = curBatch.column(0).getString(curRow);
                int pos = curBatch.column(1).getInt(curRow);
                int bin = binSize > 0 ? pos / binSize : 0;

                if (windowChr != null && (!chr.equals(windowChr) || bin != windowBin)) {
                    flushWindow();
                }

                String[] row = new String[nc];
                for (int c = 0; c < nc; c++) {
                    ColumnVector v = curBatch.column(c);
                    row[c] = v.isNull(curRow) ? "" : v.getString(curRow);
                }
                String val = row[targetCol];
                if (windowChr == null) {
                    windowChr = chr;
                    windowBin = bin;
                    extremeVal = val;
                    windowBuf.clear();
                    windowBuf.add(row);
                } else {
                    int cmp = compareValues(val, extremeVal);
                    boolean better = isMax ? cmp > 0 : cmp < 0;
                    boolean equal  = cmp == 0;
                    if (better) {
                        windowBuf.clear();
                        windowBuf.add(row);
                        extremeVal = val;
                    } else if (equal) {
                        windowBuf.add(row);
                    }
                }
                advance();
            }

            if (outRows.isEmpty()) { exhausted = true; return; }
            pending = RowBatchBuilder.build(model, outSchema, outRows, outRows.size());
        }

        private void flushWindow() {
            outQueue.addAll(windowBuf);
            windowBuf.clear();
            windowChr  = null;
            windowBin  = -1;
            extremeVal = null;
        }

        private int compareValues(String a, String b) {
            try {
                return Double.compare(Double.parseDouble(a), Double.parseDouble(b));
            } catch (NumberFormatException e) {
                return a.compareTo(b);
            }
        }
    }
}
