package org.gorpipe.gornew.physical;

import org.gorpipe.gornew.api.*;
import org.gorpipe.gornew.logical.VarJoin;

import java.util.*;

/**
 * VARJOIN, as old gorpipe's {@code SegVarOverlap} runs it, so that it answers the same.
 *
 * Right rows are read as the left variants move on and kept, grouped by a key that variants
 * which can be the same share — how they change the count of each base — until no later left
 * variant can reach them. A left variant is compared with the rows kept under its own key whose
 * spans, from position over the Ref, come within {@code fuzz} bases of its own, and joined with
 * those whose alleles make the same sequence.
 *
 * Old gorpipe decides which right rows it reads, and so which it can join, by seeking its right
 * source and moving it forward; a right row it moves past is never compared. The rules are kept
 * as they are, their state held as old gorpipe holds it, over a cursor that reads the right side
 * forward and answers as old gorpipe's source does: see {@link RightCursor}.
 */
public final class VarJoinExec implements PhysicalPlan {

    private final PhysicalPlan leftPlan;
    private final PhysicalPlan rightPlan;
    private final Schema outSchema;
    private final VarJoin.Options options;
    /** The right columns that go out, by index into the right side's schema. */
    private final int[] rightOut;

    public VarJoinExec(PhysicalPlan leftPlan, PhysicalPlan rightPlan, Schema outSchema,
                       VarJoin.Options options, int[] rightOut) {
        this.leftPlan = leftPlan;
        this.rightPlan = rightPlan;
        this.outSchema = outSchema;
        this.options = options;
        this.rightOut = rightOut.clone();
    }

    @Override public Schema schema()                { return outSchema; }
    @Override public List<PhysicalPlan> children() { return List.of(leftPlan, rightPlan); }
    @Override public long rowsOut()                { return 0; }
    @Override public String toString()             { return "VarJoinExec"; }

    @Override
    public CloseableBatchIterator execute(ExecutionContext ctx) {
        return new VarJoinIt(leftPlan.execute(ctx), rightPlan.execute(ctx), ctx, ctx.rowModel(), ctx.defaultBatchSize());
    }

    private static int[] indexes(Schema s, List<String> names) {
        int[] at = new int[names.size()];
        for (int i = 0; i < at.length; i++) at[i] = s.indexOf(names.get(i));
        return at;
    }

    private static String text(ColumnVector v, int row) {
        if (v.isNull(row)) return "";
        String s = v.getString(row);
        return s == null ? "" : s;
    }

    /** A right variant kept for comparing: where its row is in the window, its span and alleles. */
    private static final class Kept {
        int row;
        final int start;
        final int stop;
        final String ref;
        final String alt;

        Kept(int row, int start, int stop, String ref, String alt) {
            this.row = row;
            this.start = start;
            this.stop = stop;
            this.ref = ref;
            this.alt = alt;
        }
    }

    /**
     * The right side as old gorpipe's VARJOIN reads it: through a source that caches the row
     * after the last one taken, bounded to the chromosome last sought.
     *
     * Old gorpipe seeks its source back as well as forward; this cursor only reads forward. A
     * seek goes to a chromosome the left side has just reached, from a position that only grows,
     * so the rows it would read again are those already taken from later chromosomes — they stop
     * a read — and those taken from the same chromosome and left behind, which a second reading
     * would leave behind again. The first are kept aside and read again; the second are not.
     *
     * Moving to a position, unlike seeking, does not drop the cached row: it is read first, even
     * if it lies before the position.
     *
     * A right side that can be read from a position on is, at a seek, opened again there, as old
     * gorpipe's is, rather than read through to it; its rows then end with the chromosome, which
     * is where a read of them would stop.
     */
    private final class RightCursor {
        private final ExecutionContext ctx;
        private CloseableBatchIterator it;
        private RecordBatch batch;
        private int row;
        private boolean itDone;
        /** Rows read from the source but to be read again, before the rest of it. */
        private final RowBuffer aside = new RowBuffer(rightPlan.schema(), 64);
        private final ArrayDeque<Integer> front = new ArrayDeque<>();
        /** Rows taken from chromosomes after the left side's, which a seek reads again. */
        private final List<Integer> ahead = new ArrayList<>();
        /** The row at the head has been taken, and goes at the next move. */
        private boolean taken;
        /** The row at the head has been fetched, as old gorpipe caches it. */
        private boolean cached;
        /** False once a seek has found the next row on a later chromosome. */
        private boolean nextHasNext = true;

        RightCursor(CloseableBatchIterator it, ExecutionContext ctx) {
            this.it = it;
            this.ctx = ctx;
        }

        private boolean sourceHasRow() {
            while (true) {
                if (batch != null && row < batch.rowCount()) return true;
                if (batch != null) { batch.close(); batch = null; }
                if (itDone || !it.hasNext()) { itDone = true; return false; }
                batch = it.next();
                row = 0;
            }
        }

        private boolean exists() { return !front.isEmpty() || sourceHasRow(); }

        private void pop() {
            if (!front.isEmpty()) front.pollFirst();
            else row++;
        }

        private void dropTaken() {
            if (taken) {
                pop();
                taken = false;
            }
            if (front.isEmpty() && ahead.isEmpty() && aside.size() > 0) aside.clear();
        }

        boolean hasNext() {
            if (!nextHasNext) return false;
            dropTaken();
            cached = exists();
            return cached;
        }

        /** Takes the head row, which stays readable until the cursor next moves. */
        void next() {
            taken = true;
            cached = false;
        }

        String chr() {
            return front.isEmpty() ? batch.column(0).getString(row) : aside.getString(0, front.peekFirst());
        }

        int pos() {
            return front.isEmpty() ? batch.column(1).getInt(row) : aside.getInt(1, front.peekFirst());
        }

        String text(int col) {
            if (front.isEmpty()) return VarJoinExec.text(batch.column(col), row);
            int r = front.peekFirst();
            if (aside.isNull(col, r)) return "";
            String s = aside.getString(col, r);
            return s == null ? "" : s;
        }

        int copyInto(RowBuffer dst) {
            return front.isEmpty() ? dst.addRow(batch, row) : dst.copyRowFrom(aside, front.peekFirst());
        }

        /** Keeps the taken row, from a later chromosome than the left side's, for a seek to read again. */
        void keepAhead() {
            ahead.add(front.isEmpty() ? aside.addRow(batch, row) : front.peekFirst());
        }

        void seek(String chr, int pos) {
            CloseableBatchIterator from = rightPlan.executeFrom(ctx, chr, pos);
            if (from != null) {
                // Read again from the source, as old gorpipe's seek does: nothing read before
                // stays. A source may start a little before the position — a block's worth —
                // and those rows are skipped below, as any are.
                if (batch != null) { batch.close(); batch = null; }
                it.close();
                it = from;
                itDone = false;
                taken = false;
                front.clear();
                ahead.clear();
                aside.clear();
            } else {
                dropTaken();
                for (int k = ahead.size() - 1; k >= 0; k--) front.addFirst(ahead.get(k));
                ahead.clear();
            }
            cached = false;
            skipBefore(chr, pos);
            nextHasNext = true;
            if (!exists()) {
                nextHasNext = false;
            } else {
                cached = true;
                if (chr().compareTo(chr) > 0) nextHasNext = false;
            }
        }

        void moveToPosition(String chr, int pos) {
            dropTaken();
            if (cached && exists()) {
                int head;
                if (!front.isEmpty()) {
                    head = front.pollFirst();
                } else {
                    head = aside.addRow(batch, row);
                    row++;
                }
                skipBefore(chr, pos);
                front.addFirst(head);
            } else {
                skipBefore(chr, pos);
            }
        }

        private void skipBefore(String chr, int pos) {
            while (exists()) {
                int c = chr().compareTo(chr);
                if (c < 0 || (c == 0 && pos() < pos)) pop();
                else break;
            }
        }

        void close() {
            if (batch != null) { batch.close(); batch = null; }
            it.close();
        }
    }

    private final class VarJoinIt implements CloseableBatchIterator {
        private final int batchRows;
        private final CloseableBatchIterator leftIt;
        private RecordBatch leftBatch;
        private int leftRow;
        private final RightCursor right;

        private final VarJoin.Mode mode = options.mode();
        private final boolean exact = options.exact();
        private final int fuzz = options.fuzz();
        private final int maxSeg = options.maxSeg();
        private final int allShare = options.allShare();
        private final int minAllShare = options.allShare() <= 1 ? 1 : options.allShare();
        private final int lRefCol = leftPlan.schema().indexOf(options.lRef());
        private final int lAltCol = leftPlan.schema().indexOf(options.lAlt());
        private final int rRefCol = rightPlan.schema().indexOf(options.rRef());
        private final int rAltCol = rightPlan.schema().indexOf(options.rAlt());
        private final int[] lEqCols = indexes(leftPlan.schema(), options.leftEq());
        private final int[] rEqCols = indexes(rightPlan.schema(), options.rightEq());
        private final int leftCols = leftPlan.schema().size();
        private final int rightCols = rightPlan.schema().size();
        private final DataType[] leftTypes = BatchCopy.typesOf(leftPlan.schema());

        /** The right rows kept, copied out of their batches so as not to pin them. */
        private RowBuffer window = new RowBuffer(rightPlan.schema(), 1024);
        private int live;
        private final HashMap<String, ArrayList<Kept>> groups = new HashMap<>();

        // Old gorpipe's state, under its names.
        private String lastRightChr = "chr";
        private int lastRightPos = 0;
        private int maxLeftStop = -1;
        private String lastLeftChr = "chr";
        private String lastSeekChr = "chr";
        private int groupClean = 0;

        // The left row under the cursor: its matches, and how many of its output rows are written.
        // The cursor stays on the row, its batch open, until they all are.
        private boolean haveLeft;
        private int[] matches = new int[64];
        private int matchCount;
        private int outCount;
        private int outIdx;

        private RecordBatch pending;
        private boolean exhausted;

        private final RowModel model;
        private final org.gorpipe.gornew.api.kernels.CopyKernel copy;

        VarJoinIt(CloseableBatchIterator leftIt, CloseableBatchIterator rightIt, ExecutionContext ctx,
                  RowModel model, int batchRows) {
            this.batchRows = batchRows;
            this.leftIt = leftIt;
            this.right = new RightCursor(rightIt, ctx);
            this.model = model;
            this.copy = model.kernel(org.gorpipe.gornew.api.kernels.CopyKernel.class).orElse(null);
            if (leftIt.hasNext()) { leftBatch = leftIt.next(); leftRow = 0; }
        }

        private boolean hasLeft() {
            while (leftBatch != null && leftRow >= leftBatch.rowCount()) {
                leftBatch.close();
                leftBatch = leftIt.hasNext() ? leftIt.next() : null;
                leftRow = 0;
            }
            return leftBatch != null;
        }

        @Override
        public boolean hasNext() { buildIfNeeded(); return pending != null; }

        @Override
        public RecordBatch next() {
            if (!hasNext()) throw new NoSuchElementException();
            RecordBatch b = pending; pending = null; return b;
        }

        @Override public void close() {
            if (leftBatch != null) { leftBatch.close(); leftBatch = null; }
            leftIt.close();
            right.close();
        }

        private void buildIfNeeded() {
            if (pending != null || exhausted) return;
            try (RowModel.BatchBuilder builder = model.newBuilder(outSchema, batchRows)) {
                int n = 0;
                while (n < batchRows) {
                    if (haveLeft) {
                        if (outIdx < outCount) {
                            write(builder, n++);
                            outIdx++;
                            continue;
                        }
                        haveLeft = false;
                        leftRow++;
                    }
                    if (!hasLeft()) { exhausted = true; break; }
                    process();
                    haveLeft = true;
                    outIdx = 0;
                }
                if (n == 0) { exhausted = true; return; }
                pending = builder.build(n);
            }
        }

        /** Output row {@code outIdx} of the left row under the cursor. */
        private void write(RowModel.BatchBuilder builder, int n) {
            if (mode == VarJoin.Mode.INVERSE) {
                int wr = matches[outIdx];
                for (int c = 0; c < rightCols; c++) window.writeCell(builder, c, wr, c, n);
                return;
            }
            for (int c = 0; c < leftCols; c++) {
                BatchCopy.copyCell(builder, c, n, leftBatch.column(c), leftRow, leftTypes[c], copy);
            }
            switch (mode) {
                case JOIN, LEFT -> {
                    if (matchCount == 0) {
                        for (int k = 0; k < rightOut.length; k++) {
                            builder.setFromText(leftCols + k, n, options.emptyValue());
                        }
                    } else {
                        int wr = matches[outIdx];
                        for (int k = 0; k < rightOut.length; k++) {
                            window.writeCell(builder, rightOut[k], wr, leftCols + k, n);
                        }
                    }
                }
                case COUNT -> builder.setInt(leftCols, n, matchCount);
                default -> { }
            }
        }

        private String key(String ref, String alt, int start) {
            if (allShare != -1) return "#";
            if (exact) return ref + '-' + alt + (start % 16);
            return VariantAlleles.signature(ref, alt);
        }

        /**
         * What a row's {@code -xl}/{@code -xr} columns say, put before its key, as old gorpipe
         * does: their text, tab-separated, upper case with {@code -xcis}; empty without them.
         */
        private String eqPrefix(int[] cols, java.util.function.IntFunction<String> textOf) {
            if (cols.length == 0) return "";
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < cols.length; i++) {
                if (i > 0) sb.append('\t');
                sb.append(textOf.apply(cols[i]));
            }
            return options.eqIgnoreCase() ? sb.toString().toUpperCase() : sb.toString();
        }

        /** Old gorpipe's {@code process} for the left row under the cursor, its output counted. */
        private void process() {
            String lChr = leftBatch.column(0).getString(leftRow);
            int lPos = leftBatch.column(1).getInt(leftRow);
            if (!lChr.equals(lastLeftChr)) {
                groups.clear();
                window.clear();
                live = 0;
            } else {
                compactIfSparse();
            }
            String lRef = text(leftBatch.column(lRefCol), leftRow).toUpperCase();
            String lAlt = text(leftBatch.column(lAltCol), leftRow).toUpperCase();
            int leftStart = lPos;
            int leftStop = leftStart + lRef.length();

            // Read more of the right side if the left has moved on past what was read.
            if (((maxLeftStop < leftStop && lastLeftChr.equals(lChr)) || lastLeftChr.compareTo(lChr) < 0)
                    && (lastRightChr.compareTo(lChr) < 0
                        || (lastRightChr.equals(lChr) && lastRightPos <= leftStop + fuzz))) {
                if (lChr.equals(lastSeekChr) && !right.hasNext()) {
                    // nothing more on this chromosome
                } else if (lChr.compareTo(lastRightChr) > 0) {
                    right.seek(lChr, Math.max(0, lPos - fuzz - maxSeg));
                    lastSeekChr = lChr;
                } else if (lChr.equals(lastRightChr) && lPos - fuzz - maxSeg > lastRightPos) {
                    right.moveToPosition(lChr, lPos - fuzz - maxSeg);
                    lastSeekChr = lChr;
                }
                boolean keepOn = true;
                while (right.hasNext() && keepOn) {
                    right.next();
                    String rChr = right.chr();
                    int rightStart = right.pos();
                    String rRef = right.text(rRefCol).toUpperCase();
                    String rAlt = right.text(rAltCol).toUpperCase();
                    int rightStop = rightStart + rRef.length();
                    if (rChr.equals(lChr) && rightStop >= leftStart - fuzz) {
                        String rKey = eqPrefix(rEqCols, right::text) + key(rRef, rAlt, rightStart);
                        Kept k = new Kept(right.copyInto(window), rightStart, rightStop, rRef, rAlt);
                        groups.computeIfAbsent(rKey, x -> new ArrayList<>()).add(k);
                        live++;
                        lastRightChr = rChr;
                        lastRightPos = rightStart;
                    }
                    int cmp = rChr.compareTo(lChr);
                    if (cmp > 0 || (cmp == 0 && rightStart > leftStop + fuzz)) {
                        keepOn = false;
                        if (cmp > 0) right.keepAhead();
                    }
                }
            }

            matchCount = 0;
            String lKey = eqPrefix(lEqCols, c -> text(leftBatch.column(c), leftRow)) + key(lRef, lAlt, leftStart);
            ArrayList<Kept> group = groups.get(lKey);
            if (group != null) {
                int w = 0;
                for (int i = 0; i < group.size(); i++) {
                    Kept k = group.get(i);
                    boolean matched = false;
                    if (leftStart - fuzz < k.stop && leftStop + fuzz > k.start
                            && ((exact && leftStart == k.start && lRef.equals(k.ref) && lAlt.equals(k.alt))
                                || VariantAlleles.allelesFound(leftStart, lRef, lAlt, k.start, k.ref, k.alt) >= minAllShare)) {
                        if (matchCount == matches.length) matches = Arrays.copyOf(matches, matchCount * 2);
                        matches[matchCount++] = k.row;
                        matched = true;
                    }
                    // -ir writes a right row once: matched, it is not kept for a later left row.
                    if (k.stop + fuzz < leftStart || (matched && mode == VarJoin.Mode.INVERSE)) live--;
                    else group.set(w++, k);
                }
                group.subList(w, group.size()).clear();
            }
            outCount = switch (mode) {
                case JOIN, INVERSE -> matchCount;
                case LEFT -> Math.max(1, matchCount);
                case INCLUDE -> matchCount > 0 ? 1 : 0;
                case EXCLUDE -> matchCount == 0 ? 1 : 0;
                case COUNT -> 1;
            };

            if (!lChr.equals(lastLeftChr) || maxLeftStop < leftStop) maxLeftStop = leftStop;
            lastLeftChr = lChr;
            if (++groupClean == 10000) {
                // Rows no later left variant can reach, in groups it has not looked at.
                groupClean = 0;
                Iterator<ArrayList<Kept>> groupIt = groups.values().iterator();
                while (groupIt.hasNext()) {
                    ArrayList<Kept> g = groupIt.next();
                    int before = g.size();
                    g.removeIf(k -> k.stop + fuzz < leftStart);
                    live -= before - g.size();
                    if (g.isEmpty()) groupIt.remove();
                }
            }
        }

        /**
         * Rebuilds the window when most of its rows are no longer kept. Dropping a row only drops
         * its reference, so without this the window would grow for the length of a chromosome.
         */
        private void compactIfSparse() {
            if (window.size() < 4096 || window.size() < live * 4L) return;
            RowBuffer compacted = new RowBuffer(rightPlan.schema(), Math.max(1024, live * 2));
            for (ArrayList<Kept> g : groups.values()) {
                for (Kept k : g) k.row = compacted.copyRowFrom(window, k.row);
            }
            window = compacted;
        }
    }
}
