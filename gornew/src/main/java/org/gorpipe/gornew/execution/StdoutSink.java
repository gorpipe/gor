package org.gorpipe.gornew.execution;

import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.Schema;

import org.gorpipe.gornew.api.Utf8Bytes;
import org.gorpipe.gornew.api.kernels.Kernels;
import org.gorpipe.gornew.api.kernels.RenderKernel;

import java.io.PrintStream;
import java.util.List;

public final class StdoutSink {
    private final PrintStream out;
    private byte[] line = new byte[8192];
    private final StringBuilder scratch = new StringBuilder();
    /** How values become bytes; the generic one declines everything, so characters are used. */
    private RenderKernel render = Kernels.genericRender();
    private boolean norHeader;

    public StdoutSink(PrintStream out) {
        this.out = out;
    }

    public StdoutSink() {
        this(System.out);
    }

    /**
     * Renders through a model's kernel where it can.
     *
     * Rows used to be built as characters and handed to the stream, which encoded them back into
     * bytes — and for a text column, or a numeric column that kept the text it was read as, those
     * bytes were what the column already held. A caller that knows the row model passes its kernel
     * here; one that does not gets the character path, which is still correct.
     */
    public StdoutSink withRenderKernel(RenderKernel render) {
        this.render = render;
        return this;
    }

    /**
     * Writes the header as old gorpipe does in NOR context, starting with {@code #}. A query is in
     * NOR context when it starts from a NOR source; see {@link #norContext(LogicalPlan)}.
     */
    public StdoutSink withNorHeader(boolean nor) {
        this.norHeader = nor;
        return this;
    }

    /**
     * Whether a query runs in NOR context: whether the source it starts from — the first input,
     * followed down to a source — is a NOR one, as old gorpipe decides by the query's first command.
     */
    public static boolean norContext(org.gorpipe.gornew.logical.LogicalPlan plan) {
        org.gorpipe.gornew.logical.LogicalPlan p = plan;
        while (!p.children().isEmpty()) p = p.children().get(0);
        return p instanceof org.gorpipe.gornew.logical.Scan s && s.source().norContext();
    }

    public void drain(Schema schema, CloseableBatchIterator it) {
        drainCounting(schema, it);
    }

    /** Same as {@link #drain}, reporting how many rows were written. */
    public long drainCounting(Schema schema, CloseableBatchIterator it) {
        writeHeader(schema);
        long rows = 0;
        try (it) {
            while (it.hasNext()) {
                try (RecordBatch b = it.next()) {
                    writeBatch(b);
                    rows += b.rowCount();
                }
            }
        }
        return rows;
    }

    private void writeHeader(Schema schema) {
        List<org.gorpipe.gornew.api.Field> fs = schema.fields();
        StringBuilder sb = new StringBuilder();
        if (norHeader) sb.append('#');
        for (int i = 0; i < fs.size(); i++) {
            if (i > 0) sb.append('\t');
            sb.append(fs.get(i).name());
        }
        out.println(sb);
    }

    /**
     * Writes one batch as bytes.
     *
     * A row is assembled in a reused byte buffer and written once. Each value goes through the
     * render kernel, which for a column already holding UTF-8 is a copy; a value the kernel
     * declines is built as characters and encoded here, which is what a double needs.
     */
    private void writeBatch(RecordBatch batch) {
        if (writeLines(batch)) return;
        if (writeColumns(batch)) return;
        int cols = batch.schema().size();
        int n = batch.rowCount();
        // A column already holding the bytes to write — a model's own, or a view over one, such
        // as a filter's selection — is copied out as they are, whatever the kernel knows of it.
        ColumnVector[] vs = new ColumnVector[cols];
        boolean[] bytes = new boolean[cols];
        for (int c = 0; c < cols; c++) {
            vs[c] = batch.column(c);
            bytes[c] = vs[c].holdsText();
        }
        for (int r = 0; r < n; r++) {
            int p = 0;
            for (int c = 0; c < cols; c++) {
                if (c > 0) {
                    ensure(p + 1);
                    line[p++] = '\t';
                }
                ColumnVector v = vs[c];
                if (v.isNull(r)) continue;
                if (bytes[c]) {
                    ensure(p + v.byteLength(r) + 1);
                    p += v.copyBytes(r, line, p);
                    continue;
                }
                ensure(p + render.upperBound(v, r) + 1);
                int written = render.render(v, r, line, p);
                if (written == RenderKernel.DECLINED) {
                    scratch.setLength(0);
                    v.appendTo(scratch, r);
                    ensure(p + Utf8Bytes.maxEncodedLength(scratch.length()) + 1);
                    written = Utf8Bytes.encode(scratch, 0, scratch.length(), line, p);
                }
                p += written;
            }
            ensure(p + 1);
            line[p++] = '\n';
            out.write(line, 0, p);
        }
    }

    /**
     * Writes a batch that keeps its rows as lines — the line model's, or the heap model's read
     * from text — or a filter's selection over one, a whole row at a time: each
     * row is already the bytes to write, cells and tabs, empty cells empty. False for any other.
     */
    private boolean writeLines(RecordBatch batch) {
        org.gorpipe.gornew.physical.SelectionVectorBatch selected = null;
        RecordBatch base = batch;
        if (batch instanceof org.gorpipe.gornew.physical.SelectionVectorBatch s) {
            selected = s;
            base = s.parent();
        }
        byte[] block;
        int[] starts = null;
        int[] ends = null;
        org.gorpipe.gornew.line.LineRecordBatch lines = null;
        if (base instanceof org.gorpipe.gornew.line.LineRecordBatch l
                && l.schema().size() == batch.schema().size()) {
            lines = l;
            block = l.block();
        } else if (base instanceof org.gorpipe.gornew.api.HeapRecordBatch h && h.hasLines()
                && h.schema().size() == batch.schema().size()) {
            block = h.lines();
            starts = h.rowStarts();
            ends = h.rowEnds();
        } else {
            return false;
        }
        int n = batch.rowCount();
        for (int i = 0; i < n; i++) {
            int r = selected == null ? i : selected.parentRow(i);
            int from = lines != null ? lines.rowStart(r) : starts[r];
            int len = (lines != null ? lines.rowEnd(r) : ends[r]) - from;
            ensure(len + 1);
            System.arraycopy(block, from, line, 0, len);
            line[len] = '\n';
            out.write(line, 0, len + 1);
        }
        return true;
    }

    /** Where each row of a batch starts in {@link #line}, and where its next byte goes. */
    private int[] rowStart = new int[1024];
    private int[] rowPos = new int[1024];
    /** Landing space for a column's values on their way out of Arrow; see ArrowColumns. */
    private final byte[][] cellScratch = {new byte[1 << 16]};

    /**
     * Writes a batch a column at a time, the whole batch with one write.
     *
     * Going row by row, every cell asked its own column for its nullness, length and bytes —
     * calls on a different column each time, which the JIT cannot specialise, and for an Arrow
     * column an off-heap copy per cell. Here each row gets a slot as long as its cells can be,
     * the columns are written into those slots one after another, and the rows are then closed up
     * and written together. A column of Arrow text is copied out of its buffer once.
     *
     * The slot needs each cell's length, or a bound on it, before anything is written: exact for
     * a column holding its text, fixed by type for a number or boolean. A column whose cells
     * could be any length until rendered — Strings held as Java Strings — leaves the batch to the
     * row-at-a-time path, and so returns false having written nothing.
     */
    private boolean writeColumns(RecordBatch batch) {
        int cols = batch.schema().size();
        int n = batch.rowCount();
        if (cols == 0 || n == 0) return false;
        ColumnVector[] vs = new ColumnVector[cols];
        boolean[] text = new boolean[cols];
        int[] bound = new int[cols];
        for (int c = 0; c < cols; c++) {
            ColumnVector v = batch.column(c);
            vs[c] = v;
            text[c] = v.holdsText();
            if (!text[c]) {
                bound[c] = boundOf(v.type());
                if (bound[c] < 0) return false;
            }
        }
        if (rowStart.length < n) {
            rowStart = new int[Integer.highestOneBit(n) * 2];
            rowPos = new int[rowStart.length];
        }
        int[] start = rowStart;
        int[] pos = rowPos;
        // Every row carries a tab between cells and a newline after the last.
        java.util.Arrays.fill(pos, 0, n, cols);
        for (int c = 0; c < cols; c++) {
            ColumnVector v = vs[c];
            if (text[c]) {
                if (org.gorpipe.gornew.arrow.ArrowColumns.addTextLengths(v, n, pos)) continue;
                for (int r = 0; r < n; r++) {
                    if (!v.isNull(r)) pos[r] += v.byteLength(r);
                }
            } else {
                int b = bound[c];
                for (int r = 0; r < n; r++) pos[r] += b;
            }
        }
        long total = 0;
        for (int r = 0; r < n; r++) {
            start[r] = (int) total;
            total += pos[r];
        }
        if (total > Integer.MAX_VALUE - 8) return false;
        ensure((int) total);
        byte[] buf = line;
        System.arraycopy(start, 0, pos, 0, n);
        for (int c = 0; c < cols; c++) {
            ColumnVector v = vs[c];
            if (!text[c] || !org.gorpipe.gornew.arrow.ArrowColumns.writeTextCells(v, n, buf, pos,
                    cellScratch)) {
                if (text[c]) {
                    for (int r = 0; r < n; r++) {
                        if (!v.isNull(r)) pos[r] += v.copyBytes(r, buf, pos[r]);
                    }
                } else {
                    for (int r = 0; r < n; r++) {
                        if (!v.isNull(r)) pos[r] += renderNumber(v, r, buf, pos[r]);
                    }
                }
            }
            byte sep = c == cols - 1 ? (byte) '\n' : (byte) '\t';
            for (int r = 0; r < n; r++) buf[pos[r]++] = sep;
        }
        // Close up the gaps a bound left, then write the batch once.
        int w = start[0];
        for (int r = 0; r < n; r++) {
            int len = pos[r] - start[r];
            if (w != start[r]) System.arraycopy(buf, start[r], buf, w, len);
            w += len;
        }
        out.write(buf, 0, w);
        return true;
    }

    /** The most bytes a value of a type that is not text can take written out; -1 for no bound. */
    private static int boundOf(org.gorpipe.gornew.api.DataType type) {
        return switch (type) {
            case INT, LONG -> 20;
            case DOUBLE -> org.gorpipe.gornew.api.Digits.MAX_DOUBLE_BYTES;
            case BOOLEAN -> 5;
            default -> -1;
        };
    }

    /** A number or boolean through the kernel, or as characters when the kernel declines it. */
    private int renderNumber(ColumnVector v, int r, byte[] dst, int at) {
        int written = render.render(v, r, dst, at);
        if (written != RenderKernel.DECLINED) return written;
        scratch.setLength(0);
        v.appendTo(scratch, r);
        return Utf8Bytes.encode(scratch, 0, scratch.length(), dst, at);
    }

    /** Grows the row buffer so it can hold at least {@code needed} bytes. */
    private void ensure(int needed) {
        if (needed <= line.length) return;
        int grown = line.length;
        while (grown < needed) grown <<= 1;
        line = java.util.Arrays.copyOf(line, grown);
    }
}
