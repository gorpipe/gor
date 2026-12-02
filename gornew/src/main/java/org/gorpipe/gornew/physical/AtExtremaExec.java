package org.gorpipe.gornew.physical;

import org.gorpipe.gornew.api.*;

import java.util.*;

public final class AtExtremaExec implements PhysicalPlan {
    /** Rows per output batch, as configured when this step was planned. */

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
        return new AtIt(child.execute(ctx), ctx.rowModel(), ctx.defaultBatchSize());
    }

    private final class AtIt implements CloseableBatchIterator {
        /** Rows per output batch: the query's batch size. */
        private final int batchRows;
        private final CloseableBatchIterator src;
        private final org.gorpipe.gornew.api.RowModel model;
        // The rows tied for the extreme in the current bin, and the rows ready to emit. Both are
        // column buffers: holding them as text rendered every value and parsed it back when the
        // output batch was built.
        private final RowBuffer windowBuf;
        private final RowBuffer outQueue;
        private int outQueueRead;
        private String windowChr = null;
        private int windowBin   = -1;
        private boolean haveExtreme;
        private double extremeNum;
        private String extremeText;
        private RecordBatch pending = null;
        private boolean exhausted = false;

        private RecordBatch curBatch = null;
        private int curRow = 0;

        AtIt(CloseableBatchIterator src, org.gorpipe.gornew.api.RowModel model, int batchRows) {
            this.batchRows = batchRows;
            this.src = src;
            this.model = model;
            this.windowBuf = new RowBuffer(outSchema, 64);
            this.outQueue = new RowBuffer(outSchema, batchRows);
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

            // Rows are written straight into the query's model rather than buffered as text.
            try (org.gorpipe.gornew.api.RowModel.BatchBuilder builder =
                         model.newBuilder(outSchema, batchRows)) {
                int n = 0;
                while (n < batchRows) {
                    n = drainQueue(builder, n);
                    if (n >= batchRows) break;

                    if (!hasRow()) {
                        flushWindow();
                        n = drainQueue(builder, n);
                        exhausted = true;
                        break;
                    }

                    String chr = curBatch.column(0).getString(curRow);
                    int pos = curBatch.column(1).getInt(curRow);
                    int bin = binSize > 0 ? pos / binSize : 0;

                    if (windowChr != null && (!chr.equals(windowChr) || bin != windowBin)) {
                        flushWindow();
                    }

                    if (windowChr == null) {
                        windowChr = chr;
                        windowBin = bin;
                        takeExtreme();
                        windowBuf.clear();
                        windowBuf.addRow(curBatch, curRow);
                    } else {
                        int cmp = compareToExtreme();
                        boolean better = isMax ? cmp > 0 : cmp < 0;
                        if (better) {
                            windowBuf.clear();
                            windowBuf.addRow(curBatch, curRow);
                            takeExtreme();
                        } else if (cmp == 0) {
                            windowBuf.addRow(curBatch, curRow);
                        }
                    }
                    advance();
                }

                if (n == 0) { exhausted = true; return; }
                pending = builder.build(n);
            }
        }

        /** Writes as many queued rows as will fit, returning the new row count. */
        private int drainQueue(org.gorpipe.gornew.api.RowModel.BatchBuilder builder, int n) {
            while (outQueueRead < outQueue.size() && n < batchRows) {
                outQueue.writeRow(builder, outQueueRead++, n);
                n++;
            }
            if (outQueueRead == outQueue.size() && outQueue.size() > 0) {
                outQueue.clear();
                outQueueRead = 0;
            }
            return n;
        }

        /**
         * Records the target value of the row under the cursor as the bin's extreme.
         *
         * A value is treated as numeric when its text would parse as a double, which is what the
         * text comparison this replaced did. For a numeric column that is every non-null cell, so
         * the common case never touches a String.
         */
        private void takeExtreme() {
            ColumnVector v = curBatch.column(targetCol);
            DataType type = curBatch.schema().field(targetCol).type();
            if (!v.isNull(curRow) && type != DataType.STRING && type != DataType.BOOLEAN) {
                haveExtreme = true;
                extremeNum = v.getDouble(curRow);
                extremeText = null;
                return;
            }
            extremeText = v.isNull(curRow) ? "" : v.getString(curRow);
            try {
                extremeNum = Double.parseDouble(extremeText);
                haveExtreme = true;
            } catch (NumberFormatException e) {
                haveExtreme = false;
            }
        }

        /** Orders the row under the cursor against the bin's extreme. */
        private int compareToExtreme() {
            ColumnVector v = curBatch.column(targetCol);
            DataType type = curBatch.schema().field(targetCol).type();
            boolean isNum;
            double num = 0;
            String text = null;
            if (!v.isNull(curRow) && type != DataType.STRING && type != DataType.BOOLEAN) {
                isNum = true;
                num = v.getDouble(curRow);
            } else {
                text = v.isNull(curRow) ? "" : v.getString(curRow);
                try {
                    num = Double.parseDouble(text);
                    isNum = true;
                } catch (NumberFormatException e) {
                    isNum = false;
                }
            }
            // Both numeric: compare as numbers. Otherwise fall back to text, as the old
            // compareValues did when either side failed to parse.
            if (isNum && haveExtreme) return Double.compare(num, extremeNum);
            String mine = text != null ? text : renderDouble(num);
            String theirs = extremeText != null ? extremeText : renderDouble(extremeNum);
            return mine.compareTo(theirs);
        }

        private String renderDouble(double d) {
            DataType type = curBatch.schema().field(targetCol).type();
            return switch (type) {
                case INT -> Integer.toString((int) d);
                case LONG -> Long.toString((long) d);
                default -> Double.toString(d);
            };
        }

        private void flushWindow() {
            for (int r = 0; r < windowBuf.size(); r++) {
                outQueue.copyRowFrom(windowBuf, r);
            }
            windowBuf.clear();
            windowChr = null;
            windowBin = -1;
            haveExtreme = false;
            extremeText = null;
        }

    }
}
