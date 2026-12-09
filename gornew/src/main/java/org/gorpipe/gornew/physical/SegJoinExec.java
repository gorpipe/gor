package org.gorpipe.gornew.physical;

import org.gorpipe.gornew.api.*;
import org.gorpipe.gornew.logical.SegJoin;
import org.gorpipe.gornew.logical.VarJoin;

import java.util.*;

/**
 * JOIN of spans — positions, segments and variants — as old gorpipe's {@code SegOverlap} runs
 * it, so that it answers the same.
 *
 * Each left row is taken with the next one in view. Right rows are read as the left side moves
 * on, and a right row is kept for later only if it can reach the next left row; it is kept with
 * the rows that share its {@code -xl}/{@code -xr} text. A left row is compared first with the
 * rows kept under its own text, then with the rows read for it, and joins each whose span comes
 * within {@code fuzz} bases of its own.
 *
 * Old gorpipe decides which right rows it reads, and so which it can join, by seeking its right
 * source and moving it forward, never further back than {@code maxSeg} before a left row; a
 * longer segment that starts before that is not seen. The rules are kept as they are, their
 * state held as old gorpipe holds it, over {@link OldRightCursor}.
 */
public final class SegJoinExec implements PhysicalPlan {

    /** Old gorpipe's chromosome before any other, where its JOIN starts. */
    private static final String FIRST_CHROM = "!";

    private final PhysicalPlan leftPlan;
    private final PhysicalPlan rightPlan;
    private final Schema outSchema;
    private final SegJoin.Options options;
    /** The right columns that go out, by index into the right side's schema. */
    private final int[] rightOut;

    public SegJoinExec(PhysicalPlan leftPlan, PhysicalPlan rightPlan, Schema outSchema,
                       SegJoin.Options options, int[] rightOut) {
        this.leftPlan = leftPlan;
        this.rightPlan = rightPlan;
        this.outSchema = outSchema;
        this.options = options;
        this.rightOut = rightOut.clone();
    }

    @Override public Schema schema()                { return outSchema; }
    @Override public List<PhysicalPlan> children() { return List.of(leftPlan, rightPlan); }
    @Override public long rowsOut()                { return 0; }

    @Override
    public String toString() {
        return "SegJoinExec(" + options.leftKind() + "-" + options.rightKind() + ", " + options.mode() + ")";
    }

    @Override
    public CloseableBatchIterator execute(ExecutionContext ctx) {
        return new SegJoinIt(leftPlan.execute(ctx), rightPlan.execute(ctx), ctx, ctx.rowModel(),
                ctx.defaultBatchSize());
    }

    private static int[] indexes(Schema s, List<String> names) {
        int[] at = new int[names.size()];
        for (int i = 0; i < at.length; i++) at[i] = s.indexOf(names.get(i));
        return at;
    }

    /** A cell read as a whole number, as old gorpipe reads a stop: its text, parsed. */
    private static int intOf(ColumnVector v, int row, String side, int col) {
        if (!v.isNull(row)) {
            if (v.type() == DataType.INT) return v.getInt(row);
            try {
                return Integer.parseInt(OldRightCursor.text(v, row).trim());
            } catch (NumberFormatException ignored) {
                // reported below
            }
        }
        throw new IllegalArgumentException("Illegal stop position in column #" + (col + 1)
                + " in the JOIN " + side + "-source: '" + OldRightCursor.text(v, row) + "'");
    }

    /** Old gorpipe's distance between two spans: 0 when they overlap, signed otherwise. */
    public static int distance(int lStart, int lStop, int rStart, int rStop) {
        if (lStart < rStop && lStop > rStart) return 0;
        int fromStart = distSnpSeg(lStart + 1, rStart, rStop);
        int fromStop = distSnpSeg(lStop, rStart, rStop);
        return Math.abs(fromStart) < Math.abs(fromStop) ? fromStart : fromStop;
    }

    private static int distSnpSeg(int pos, int start, int stop) {
        if (start < pos && pos <= stop) return 0;
        if (pos <= start) return start + 1 - pos;
        return stop - pos;
    }

    /** A right row kept for a later left row: where it is in the window, and its span. */
    private static final class Kept {
        int row;
        final String chr;
        final int start;
        final int stop;

        Kept(int row, String chr, int start, int stop) {
            this.row = row;
            this.chr = chr;
            this.start = start;
            this.stop = stop;
        }
    }

    private final class SegJoinIt implements CloseableBatchIterator {
        private final int batchRows;
        private final CloseableBatchIterator leftIt;
        private RecordBatch leftBatch;
        private int leftRow;
        /** The batch after the left one, read early to see the next left row; null if none. */
        private RecordBatch nextBatch;
        private boolean leftDone;
        private final OldRightCursor right;

        private final VarJoin.Mode mode = options.mode();
        private final SegJoin.Kind leftKind = options.leftKind();
        private final SegJoin.Kind rightKind = options.rightKind();
        private final boolean rightSnp = rightKind == SegJoin.Kind.SNP;
        private final int fuzz = options.fuzz();
        private final int maxSeg = options.maxSeg();
        private final int lRefCol = options.lRef() == null ? -1 : leftPlan.schema().indexOf(options.lRef());
        private final int[] lEqCols = indexes(leftPlan.schema(), options.leftEq());
        private final int[] rEqCols = indexes(rightPlan.schema(), options.rightEq());
        private final boolean useGroup = lEqCols.length > 0;
        private final int leftCols = leftPlan.schema().size();
        private final int rightCols = rightPlan.schema().size();
        private final DataType[] leftTypes = BatchCopy.typesOf(leftPlan.schema());
        private final boolean distance = options.distance();
        /** Whether the right rows matched are written out, rather than only counted. */
        private final boolean writesRight = mode == VarJoin.Mode.JOIN || mode == VarJoin.Mode.LEFT
                || mode == VarJoin.Mode.INVERSE;

        /** The right rows kept, copied out of their batches so as not to pin them. */
        private RowBuffer window = new RowBuffer(rightPlan.schema(), 1024);
        private int live;
        private final ArrayList<Kept> single = new ArrayList<>();
        private final HashMap<String, ArrayList<Kept>> groups = new HashMap<>();

        // Old gorpipe's state, under its names.
        private String lastRightChr = FIRST_CHROM;
        private int lastRightPos = 0;
        private int maxLeftStop = -1;
        private String lastLeftChr = FIRST_CHROM;
        private String lastSeekChr = FIRST_CHROM;
        private int groupClean = 0;

        // The left row under the cursor: its span, its matches, and how many of its output rows
        // are written. The cursor stays on the row, its batch open, until they all are.
        private int leftStart;
        private int leftStop;
        private boolean haveLeft;
        private int[] matches = new int[64];
        private int[] matchStart = new int[64];
        private int[] matchStop = new int[64];
        private int matchCount;
        private int outCount;
        private int outIdx;

        private RecordBatch pending;
        private boolean exhausted;

        private final RowModel model;
        private final org.gorpipe.gornew.api.kernels.CopyKernel copy;

        SegJoinIt(CloseableBatchIterator leftIt, CloseableBatchIterator rightIt, ExecutionContext ctx,
                  RowModel model, int batchRows) {
            this.batchRows = batchRows;
            this.leftIt = leftIt;
            this.right = new OldRightCursor(rightPlan, rightIt, ctx);
            this.model = model;
            this.copy = model.kernel(org.gorpipe.gornew.api.kernels.CopyKernel.class).orElse(null);
            leftBatch = nextLeftBatch();
            leftRow = 0;
        }

        private RecordBatch nextLeftBatch() {
            while (!leftDone && leftIt.hasNext()) {
                RecordBatch b = leftIt.next();
                if (b.rowCount() > 0) return b;
                b.close();
            }
            leftDone = true;
            return null;
        }

        /** Whether there is a left row under the cursor, moving to the next batch if need be. */
        private boolean hasLeft() {
            if (leftBatch != null && leftRow >= leftBatch.rowCount()) {
                leftBatch.close();
                leftBatch = nextBatch != null ? nextBatch : nextLeftBatch();
                nextBatch = null;
                leftRow = 0;
            }
            return leftBatch != null;
        }

        /** The batch and row of the left row after the one under the cursor; null batch if none. */
        private RecordBatch nextRowBatch() {
            if (leftRow + 1 < leftBatch.rowCount()) return leftBatch;
            if (nextBatch == null) nextBatch = nextLeftBatch();
            return nextBatch;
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
            if (nextBatch != null) { nextBatch.close(); nextBatch = null; }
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
            if (writeAsLine(builder, n)) return;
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
                    int at = leftCols;
                    if (matchCount == 0) {
                        int extra = outSchema.size() - leftCols;
                        for (int k = 0; k < extra; k++) builder.setFromText(at + k, n, options.emptyValue());
                        return;
                    }
                    if (distance) {
                        builder.setInt(at++, n, SegJoinExec.distance(leftStart, leftStop,
                                matchStart[outIdx], matchStop[outIdx]));
                    }
                    int wr = matches[outIdx];
                    for (int k = 0; k < rightOut.length; k++) window.writeCell(builder, rightOut[k], wr, at + k, n);
                }
                case COUNT -> builder.setInt(leftCols, n, matchCount);
                default -> { }
            }
        }

        /** The output row being put together as one line, and where each of its cells ends. */
        private byte[] line = new byte[256];
        private int[] lineEnds;
        private byte[] emptyBytes;

        /**
         * Writes output row {@code outIdx} as one line, where the builder takes lines and every
         * part of it is text already: the left row's line as it was read, then each added cell
         * after a tab. A cell at a time, the left row's cells were copied one by one into the
         * builder, which laid them out into a line again. Declines, writing nothing, where a part
         * is not text in hand or the builder does not take the line.
         */
        private boolean writeAsLine(RowModel.BatchBuilder builder, int n) {
            if (mode == VarJoin.Mode.INVERSE || !LineRows.has(leftBatch)) return false;
            int outCols = outSchema.size();
            if (lineEnds == null) lineEnds = new int[outCols];
            byte[] src = LineRows.block(leftBatch);
            int from = LineRows.rowStart(leftBatch, leftRow);
            int len = LineRows.cellEnd(leftBatch, leftCols - 1, leftRow) - from;
            int at = ensureLine(0, len);
            System.arraycopy(src, from, line, 0, len);
            for (int c = 0; c < leftCols; c++) lineEnds[c] = LineRows.cellEnd(leftBatch, c, leftRow) - from;
            at = len;
            int col = leftCols;
            switch (mode) {
                case COUNT -> {
                    at = ensureLine(at, 21);
                    line[at++] = '\t';
                    at += Digits.write(matchCount, line, at);
                    lineEnds[col++] = at;
                }
                case JOIN, LEFT -> {
                    if (matchCount == 0) {
                        if (emptyBytes == null) {
                            emptyBytes = options.emptyValue() == null ? new byte[0]
                                    : options.emptyValue().getBytes(java.nio.charset.StandardCharsets.UTF_8);
                        }
                        for (; col < outCols; col++) {
                            at = ensureLine(at, emptyBytes.length + 1);
                            line[at++] = '\t';
                            System.arraycopy(emptyBytes, 0, line, at, emptyBytes.length);
                            at += emptyBytes.length;
                            lineEnds[col] = at;
                        }
                    } else {
                        if (distance) {
                            at = ensureLine(at, 21);
                            line[at++] = '\t';
                            at += Digits.write(SegJoinExec.distance(leftStart, leftStop,
                                    matchStart[outIdx], matchStop[outIdx]), line, at);
                            lineEnds[col++] = at;
                        }
                        int wr = matches[outIdx];
                        for (int k = 0; k < rightOut.length; k++) {
                            int c = rightOut[k];
                            if (!window.holdsText(c)) return false;
                            at = ensureLine(at, 1);
                            line[at++] = '\t';
                            if (!window.isNull(c, wr)) {
                                int s = window.textStart(c, wr);
                                int e = window.textEnd(c, wr);
                                at = ensureLine(at, e - s);
                                System.arraycopy(window.textBytes(c), s, line, at, e - s);
                                at += e - s;
                            }
                            lineEnds[col++] = at;
                        }
                    }
                }
                default -> {
                    return false;
                }
            }
            if (col != outCols) return false;
            return builder.appendLine(n, line, 0, lineEnds, 0);
        }

        /** Makes room for {@code more} bytes after {@code at} in the line; returns {@code at}. */
        private int ensureLine(int at, int more) {
            if (at + more > line.length) line = Arrays.copyOf(line, Math.max(line.length * 2, at + more));
            return at;
        }

        /** The text of a row's {@code -xl}/{@code -xr} columns, tab-separated, as old gorpipe keys it. */
        private String eqKey(int[] cols, java.util.function.IntFunction<String> textOf) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < cols.length; i++) {
                if (i > 0) sb.append('\t');
                sb.append(textOf.apply(cols[i]));
            }
            return options.eqIgnoreCase() ? sb.toString().toUpperCase() : sb.toString();
        }

        private ArrayList<Kept> groupOf(String key) {
            return useGroup ? groups.computeIfAbsent(key, k -> new ArrayList<>()) : single;
        }

        private void match(int row, int start, int stop) {
            if (matchCount == matches.length) {
                matches = Arrays.copyOf(matches, matchCount * 2);
                matchStart = Arrays.copyOf(matchStart, matchCount * 2);
                matchStop = Arrays.copyOf(matchStop, matchCount * 2);
            }
            matches[matchCount] = row;
            matchStart[matchCount] = start;
            matchStop[matchCount] = stop;
            matchCount++;
        }

        /** A left row's span, as old gorpipe works it out for the kind of row it is. */
        private int startOf(RecordBatch b, int r) {
            int pos = b.column(1).getInt(r);
            return leftKind == SegJoin.Kind.SEG ? pos : pos - 1;
        }

        private int stopOf(RecordBatch b, int r, int start) {
            return switch (leftKind) {
                case SNP -> start + 1;
                case SEG -> intOf(b.column(2), r, "left", 2);
                case VAR -> start + OldRightCursor.text(b.column(lRefCol), r).length();
            };
        }

        /** Old gorpipe's {@code nested_process} for the left row under the cursor, its output counted. */
        private void process() {
            compactIfSparse();
            String lChr = leftBatch.column(0).getString(leftRow);
            int lPos = leftBatch.column(1).getInt(leftRow);
            leftStart = startOf(leftBatch, leftRow);
            leftStop = stopOf(leftBatch, leftRow, leftStart);
            RecordBatch nb = nextRowBatch();
            int nr = nb == leftBatch ? leftRow + 1 : 0;
            String nextChr = nb == null ? null : nb.column(0).getString(nr);
            int nextStart = nb == null ? 0 : startOf(nb, nr);

            matchCount = 0;
            String lKey = useGroup ? eqKey(lEqCols, c -> OldRightCursor.text(leftBatch.column(c), leftRow)) : null;
            boolean inverse = mode == VarJoin.Mode.INVERSE;

            // The rows kept under the left row's text.
            ArrayList<Kept> group = groupOf(lKey);
            int w = 0;
            for (int i = 0; i < group.size(); i++) {
                Kept k = group.get(i);
                boolean again = true;
                if (lChr.equals(k.chr) && leftStart - fuzz < k.stop && leftStop + fuzz > k.start) {
                    match(k.row, k.start, k.stop);
                    if (inverse) again = false;
                }
                int c = k.chr.compareTo(lChr);
                if (again && !((c == 0 && k.stop + fuzz < leftStart) || c < 0)) group.set(w++, k);
                else live--;
            }
            group.subList(w, group.size()).clear();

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
                    right.moveToPosition(lChr, rightSnp ? Math.max(0, lPos - fuzz - maxSeg) : lPos - fuzz - maxSeg);
                    lastSeekChr = lChr;
                }
                boolean keepOn = true;
                while (keepOn && right.hasNext()) {
                    right.next();
                    String rChr = right.chr();
                    int rPos = right.pos();
                    int rightStart;
                    int rightStop;
                    if (rightSnp) {
                        rightStart = rPos - 1;
                        rightStop = rPos;
                    } else {
                        rightStart = rPos;
                        rightStop = right.intAt(2);
                    }
                    String rKey = useGroup ? eqKey(rEqCols, right::text) : null;
                    boolean again = true;
                    int row = -1;
                    if (lChr.equals(rChr) && leftStart - fuzz < rightStop && leftStop + fuzz > rightStart
                            && (!useGroup || lKey.equals(rKey))) {
                        if (writesRight) row = right.copyInto(window);
                        match(row, rightStart, rightStop);
                        if (inverse) again = false;
                    }
                    lastRightChr = rChr;
                    lastRightPos = rightStart;
                    if (again && nextChr != null) {
                        int cn = rChr.compareTo(nextChr);
                        if ((cn == 0 && rightStop >= nextStart - fuzz) || cn > 0) {
                            if (row < 0 && writesRight) row = right.copyInto(window);
                            groupOf(rKey).add(new Kept(row, rChr, rightStart, rightStop));
                            live++;
                        }
                    }
                    int cmp = rChr.compareTo(lChr);
                    if (cmp > 0 || (cmp == 0 && rightStart > leftStop + fuzz)) {
                        keepOn = false;
                        if (cmp > 0) right.keepAhead();
                    }
                }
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
            if (useGroup && ++groupClean == 100000) {
                // Rows no later left row can reach, in groups it has not looked at.
                groupClean = 0;
                if (groups.size() > 1) {
                    Iterator<ArrayList<Kept>> it = groups.values().iterator();
                    while (it.hasNext()) {
                        ArrayList<Kept> g = it.next();
                        int before = g.size();
                        g.removeIf(k -> {
                            int c = k.chr.compareTo(lChr);
                            return (c == 0 && k.stop + fuzz < leftStart) || c < 0;
                        });
                        live -= before - g.size();
                        if (g.isEmpty()) it.remove();
                    }
                }
            }
        }

        /**
         * Rebuilds the window when most of its rows are no longer kept. Dropping a row only drops
         * its reference, so without this the window would grow for the length of a chromosome.
         * Called before a left row is matched, when no output refers to the window.
         */
        private void compactIfSparse() {
            if (!writesRight || window.size() < 4096 || window.size() < live * 4L) return;
            RowBuffer compacted = new RowBuffer(rightPlan.schema(), Math.max(1024, live * 2));
            for (Kept k : single) k.row = compacted.copyRowFrom(window, k.row);
            for (ArrayList<Kept> g : groups.values()) {
                for (Kept k : g) k.row = compacted.copyRowFrom(window, k.row);
            }
            window = compacted;
        }
    }
}
