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
     * Writes a batch that keeps its rows as lines — the line model's, or the heap or Arrow model's
     * read from text — or a filter's selection over one, a whole row at a time: each
     * row is already the bytes to write, cells and tabs, empty cells empty. False for any other.
     */
    private boolean writeLines(RecordBatch batch) {
        org.gorpipe.gornew.physical.SelectionVectorBatch selected = null;
        RecordBatch base = batch;
        if (batch instanceof org.gorpipe.gornew.physical.SelectionVectorBatch s) {
            selected = s;
            base = s.parent();
        }
        org.gorpipe.gornew.line.LineRecordBatch lines = null;
        org.gorpipe.gornew.api.LinesBatch kept = null;
        byte[] block;
        if (base instanceof org.gorpipe.gornew.line.LineRecordBatch l
                && l.schema().size() == batch.schema().size()) {
            lines = l;
            block = l.block();
        } else if (base instanceof org.gorpipe.gornew.api.LinesBatch h && h.hasLines()
                && h.schema().size() == batch.schema().size()) {
            kept = h;
            block = h.lines();
        } else {
            return false;
        }
        // The batch's rows end to end, then one write: a write a row cost a call into the
        // stream per row, which for short rows took longer than gathering them.
        int n = batch.rowCount();
        int at = 0;
        for (int i = 0; i < n; i++) {
            int r = selected == null ? i : selected.parentRow(i);
            int from = lines != null ? lines.rowStart(r) : kept.rowStart(r);
            int len = (lines != null ? lines.rowEnd(r) : kept.rowEnd(r)) - from;
            ensure(at + len + 1);
            System.arraycopy(block, from, line, at, len);
            at += len;
            line[at++] = '\n';
        }
        if (at > 0) out.write(line, 0, at);
        return true;
    }

    /** The batch laid out as lines a column at a time; made on first use. */
    private BatchLines columns;

    /**
     * Writes a batch a column at a time, the whole batch with one write; see {@link BatchLines}.
     * False, having written nothing, for a batch with a column whose cells have no length bound.
     */
    private boolean writeColumns(RecordBatch batch) {
        int cols = batch.schema().size();
        ColumnVector[] vs = new ColumnVector[cols];
        for (int c = 0; c < cols; c++) vs[c] = batch.column(c);
        if (columns == null) columns = new BatchLines(render);
        if (!columns.lay(vs, batch.rowCount(), null)) return false;
        out.write(columns.bytes(), 0, columns.length());
        return true;
    }

    /** Grows the row buffer so it can hold at least {@code needed} bytes. */
    private void ensure(int needed) {
        if (needed <= line.length) return;
        int grown = line.length;
        while (grown < needed) grown <<= 1;
        line = java.util.Arrays.copyOf(line, grown);
    }
}
