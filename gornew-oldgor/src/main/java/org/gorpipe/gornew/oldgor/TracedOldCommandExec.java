package org.gorpipe.gornew.oldgor;

import gorsat.Commands.Analysis;
import org.gorpipe.gor.model.Row;
import org.gorpipe.gor.model.RowBase;
import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DerivedRecordBatch;
import org.gorpipe.gornew.api.ExecutionContext;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.RowModel;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.logical.OldHeader;
import org.gorpipe.gornew.physical.PhysicalPlan;
import org.gorpipe.gornew.physical.SelectionVectorBatch;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.StringJoiner;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * An old gorpipe command whose rows can be traced back to the input rows they came from: one
 * output row for each input row, in order (REPLACE, ROWNUM; RANK and GRANNO, which hand a bin's
 * rows on when the bin closes), or one or none for each as it comes (TRYWHERE, SKIP).
 *
 * Such a command is shown only what it reads. It is set up against the full header it was
 * described with — so an argument naming columns by number or by range means what it meant — but
 * every cell it does not read is left empty, so a row costs the text of a few cells rather than
 * of all of them. Its output is then put together from two places: every column it hands on
 * unchanged is the input's own vector, or a selection over it when rows were dropped, and only
 * the columns it makes are taken from the text it wrote.
 *
 * The claim about rows is checked as the command runs, so that values are never paired with the
 * wrong rows. A command passing every row on may do so later than it took it: the rows it hands
 * out are paired with the input rows in order, an input batch going on once all its rows have
 * been answered, and the query fails if more rows come out than went in, fewer by the end, or
 * one at another position than the row it is paired with. A command keeping some rows must
 * answer each row as it takes it.
 *
 * A batch of the line model holds each row as a line already; when the command sees every input
 * column in place, that line is handed over as it is, which is cheaper than leaving cells out.
 */
public final class TracedOldCommandExec implements PhysicalPlan {

    private final PhysicalPlan input;
    private final Supplier<Analysis> analysisFactory;
    private final Schema outputSchema;
    private final int[] layout;
    private final String label;
    private final int[] infer;

    private final List<String> described;
    private final int width;
    /** Which described columns the command reads, and so is shown; Chrom and Pos always. */
    private final boolean[] shown;
    /** For each output column, the input column it carries, or -1 for one the command makes. */
    private final int[] carried;
    /**
     * The output columns not carried from the input, as positions in the output: those the
     * command makes, and those it would carry but that were dropped before it, which nothing
     * after it reads and which are left empty.
     */
    private final int[] made;
    private final Schema madeSchema;
    /** For each of {@code made}, whether its values are the command's, rather than left empty. */
    private final boolean[] fromCommand;
    private final boolean anyFromCommand;
    /** Whether every input column reaches the command where the described header has it. */
    private final boolean inPlace;
    private final boolean preserved;
    private final AtomicLong rowsOutCount = new AtomicLong();

    /** Given every column's type as the input declares it. */
    public TracedOldCommandExec(PhysicalPlan input, Supplier<Analysis> analysisFactory, Schema outputSchema,
                                OldHeader header, int[] layout, String label) {
        this(input, analysisFactory, outputSchema, header, layout, label, new int[0]);
    }

    /**
     * @param header what old gorpipe said about the command when the query was parsed
     * @param layout for each column of the described header, where it is in the input, or -1
     * @param infer  the described columns to give the type old gorpipe would infer
     */
    public TracedOldCommandExec(PhysicalPlan input, Supplier<Analysis> analysisFactory, Schema outputSchema,
                                OldHeader header, int[] layout, String label, int[] infer) {
        if (!(header.described() && header.rows() != OldHeader.Rows.UNKNOWN)) {
            throw new IllegalArgumentException(
                    "requirement failed: A traced command needs a description and a claim about its rows");
        }
        this.input = input;
        this.analysisFactory = analysisFactory;
        this.outputSchema = outputSchema;
        this.layout = layout;
        this.label = label;
        this.infer = infer;
        this.described = header.in();
        this.width = described.size();

        shown = new boolean[width];
        for (int k = 0; k < width; k++) {
            shown[k] = layout[k] >= 0 && (k < 2 || header.reads() == null || header.reads().contains(described.get(k)));
        }

        boolean[] taken = new boolean[width];
        carried = new int[header.out().size()];
        for (int j = 0; j < carried.length; j++) {
            String source = header.from().get(j);
            int k = 0;
            while (k < width && (source == null || taken[k] || !Objects.equals(described.get(k), source))) k++;
            if (k < width && layout[k] >= 0) {
                taken[k] = true;
                carried[j] = layout[k];
            } else {
                carried[j] = -1;
            }
        }

        int nMade = 0;
        for (int c : carried) if (c < 0) nMade++;
        made = new int[nMade];
        fromCommand = new boolean[nMade];
        boolean any = false;
        for (int j = 0, m = 0; j < carried.length; j++) {
            if (carried[j] < 0) {
                made[m] = j;
                fromCommand[m] = header.from().get(j) == null;
                any |= fromCommand[m];
                m++;
            }
        }
        anyFromCommand = any;
        madeSchema = outputSchema.project(made);
        inPlace = OldAnalysisAdapter.isIdentity(layout);
        preserved = header.rows() == OldHeader.Rows.PRESERVED;
        if (!(preserved || !anyFromCommand)) {
            throw new IllegalArgumentException(
                    "requirement failed: A command that drops rows cannot also make columns here");
        }
    }

    @Override
    public Schema schema() {
        return outputSchema;
    }

    @Override
    public List<PhysicalPlan> children() {
        return List.of(input);
    }

    @Override
    public long rowsOut() {
        return rowsOutCount.get();
    }

    @Override
    public String toString() {
        StringJoiner sees = new StringJoiner(",");
        for (int k = 0; k < width; k++) if (shown[k]) sees.add(described.get(k));
        return "TracedOldCommandExec(" + label + " | sees " + sees + ")";
    }

    @Override
    public CloseableBatchIterator execute(ExecutionContext ctx) {
        Schema inSchema = input.schema();
        SinkAnalysis sink = new SinkAnalysis();
        Analysis head = analysisFactory.get().$bar(sink);
        OldAnalysisAdapter.Ahead inner = new OldAnalysisAdapter.Ahead(input.execute(ctx));
        try {
            head.setRowHeader(OldAnalysisAdapter.typedHeader(
                    OldAnalysisAdapter.rowHeaderOf(inSchema, described, layout, false), inner, layout, false, infer));
            head.securedSetup(null);
        } catch (Throwable e) {
            inner.close();
            throw e;
        }
        return new TracedIterator(inner, head, sink, ctx.rowModel());
    }

    private final class TracedIterator implements CloseableBatchIterator {
        private final CloseableBatchIterator inner;
        private final Analysis head;
        private final SinkAnalysis sink;
        private final RowModel model;
        private final StringBuilder line = new StringBuilder();
        /** The chromosome rows made here share. */
        private final RowBytes rowBytes = new RowBytes();
        private RecordBatch pending;
        /** Input batches whose rows the command has taken, oldest first, not all answered yet. */
        private final ArrayDeque<Waiting> waiting = new ArrayDeque<>();
        private boolean finished = false;
        private boolean closed = false;

        TracedIterator(CloseableBatchIterator inner, Analysis head, SinkAnalysis sink, RowModel model) {
            this.inner = inner;
            this.head = head;
            this.sink = sink;
            this.model = model;
        }

        @Override
        public boolean hasNext() {
            if (closed) return false;
            while (pending == null && (!finished || !waiting.isEmpty())) {
                if (!waiting.isEmpty() && waiting.peekFirst().done()) {
                    pending = answered(waiting.pollFirst());
                } else if (finished) {
                    throw new IllegalStateException(label + " handed out " + waiting.peekFirst().got
                            + " rows for an input batch of " + waiting.peekFirst().rows + " by the end");
                } else if (!head.wantsNoMore() && inner.hasNext()) {
                    // A command with all the rows it wants (FIRST, UNTIL) is asked for no more.
                    RecordBatch b = inner.next();
                    if (preserved) {
                        take(b);
                        pending = null;
                    } else {
                        pending = traced(b);
                    }
                } else {
                    finish();
                }
            }
            return pending != null;
        }

        @Override
        public RecordBatch next() {
            if (!hasNext()) throw new NoSuchElementException();
            RecordBatch b = pending;
            pending = null;
            rowsOutCount.addAndGet(b.rowCount());
            return b;
        }

        @Override
        public void close() {
            if (closed) return;
            closed = true;
            try {
                if (pending != null) pending.close();
                while (!waiting.isEmpty()) waiting.pollFirst().batch.close();
                if (!finished) {
                    finished = true;
                    head.securedFinish(null);
                }
            } finally {
                inner.close();
            }
        }

        private void finish() {
            finished = true;
            head.securedFinish(null);
            if (preserved) {
                pair();
            } else if (sink.size() > 0) {
                int n = sink.size();
                sink.clear();
                throw new IllegalStateException(label + " handed out " + n + " rows at the end; it was taken to "
                        + "pass each row on as it came");
            }
        }

        /** Feeds a batch to a command that passes every row on, whenever it does. */
        private void take(RecordBatch b) {
            if (b.rowCount() == 0) {
                b.close();
                return;
            }
            Waiting w = new Waiting(b, anyFromCommand ? new Row[b.rowCount()] : null);
            waiting.addLast(w);
            for (int r = 0; r < w.rows; r++) head.process(rowOf(b, r));
            pair();
            // A row-preserving command answers every row it is given: one that stops wanting rows
            // part way through a batch would leave rows of it unanswered, and fails at the end.
        }

        /** Pairs the rows the command has handed out with the input rows not yet answered, in order. */
        private void pair() {
            Iterator<Waiting> it = waiting.iterator();
            Waiting w = null;
            for (int i = 0; i < sink.size(); i++) {
                while ((w == null || w.done()) && it.hasNext()) w = it.next();
                if (w == null || w.done()) {
                    int extra = sink.size() - i;
                    sink.clear();
                    throw new IllegalStateException(label + " handed out " + extra + " rows more than it was given; "
                            + "it was taken to give exactly one for each");
                }
                Row out = sink.get(i);
                // Rows are paired by order alone; one at another position shows that order was not kept.
                int expected = w.batch.column(1).getInt(w.got);
                if (out.pos != expected) {
                    sink.clear();
                    throw new IllegalStateException(label + " handed out a row at position " + out.pos + " for "
                            + "one at " + expected + "; it was taken to keep the rows' order");
                }
                if (w.outRows != null) w.outRows[w.got] = out;
                w.got++;
            }
            sink.clear();
        }

        /** A batch all of whose rows have been answered, put together. */
        private RecordBatch answered(Waiting w) {
            boolean ok = false;
            try {
                RecordBatch result = assemble(w.batch, w.outRows, w.rows);
                ok = true;
                return result;
            } finally {
                if (!ok) w.batch.close();
            }
        }

        /** Runs one input batch through a command that keeps rows; null when no row of it went on. */
        private RecordBatch traced(RecordBatch b) {
            boolean ok = false;
            try {
                int n = b.rowCount();
                int[] selection = new int[n];
                int kept = 0;
                for (int r = 0; r < n && !head.wantsNoMore(); r++) {
                    head.process(rowOf(b, r));
                    int got = sink.size();
                    if (got > 1) {
                        throw new IllegalStateException(label + " gave " + got + " rows for one input row; it was "
                                + "taken to give one or none");
                    }
                    if (got == 1) {
                        selection[kept] = r;
                        kept++;
                        sink.clear();
                    }
                }
                if (kept == 0) {
                    b.close();
                    ok = true;
                    return null;
                }
                RecordBatch base = kept == n ? b : SelectionVectorBatch.of(b, selection, kept);
                RecordBatch result = assemble(base, null, kept);
                ok = true;
                return result;
            } finally {
                if (!ok) b.close();
            }
        }

        /** The output: the input's own vectors for carried columns, the command's text for the rest. */
        private RecordBatch assemble(RecordBatch base, Row[] outRows, int n) {
            // A command that keeps every column as it is, in place, hands on the input itself:
            // a batch read from text then keeps its lines, and is written out as them.
            if (made.length == 0 && carriesAllInPlace(base) && outputSchema.equals(base.schema())) return base;
            List<RecordBatch> parents = new ArrayList<>(2);
            parents.add(base);
            RecordBatch madeBatch = null;
            if (made.length > 0) {
                madeBatch = buildMade(outRows, n);
                parents.add(madeBatch);
            }
            List<ColumnVector> columns = new ArrayList<>(carried.length);
            int nextMade = 0;
            for (int c : carried) {
                if (c >= 0) {
                    columns.add(base.column(c));
                } else {
                    columns.add(madeBatch.column(nextMade));
                    nextMade++;
                }
            }
            return DerivedRecordBatch.of(outputSchema, columns, n, parents);
        }

        /** Whether the output is the input's columns, every one, in their order. */
        private boolean carriesAllInPlace(RecordBatch base) {
            if (carried.length != base.schema().size()) return false;
            for (int j = 0; j < carried.length; j++) {
                if (carried[j] != j) return false;
            }
            return true;
        }

        private RecordBatch buildMade(Row[] rows, int n) {
            try (RowModel.BatchBuilder builder = model.newBuilder(madeSchema, n)) {
                for (int i = 0; i < n; i++) {
                    Row row = rows == null ? null : rows[i];
                    for (int m = 0; m < made.length; m++) {
                        if (!fromCommand[m]) {
                            builder.setNull(m, i);
                        } else {
                            int col = made[m];
                            if (col >= 2 && row instanceof RowBase rb && col < rb.numCols()) {
                                // The cell is read where it lies in the row's text: a number
                                // column parses it there, with no String made for it.
                                int from = rb.sa(col - 1) + 1;
                                builder.setFromText(m, i, rb.getAllCols(), from, rb.sa(col));
                                continue;
                            }
                            CharSequence text;
                            if (col == 0) text = row.chr;
                            else if (col == 1) text = Integer.toString(row.pos);
                            else text = row.colAsString(col);
                            builder.setFromText(m, i, text == null ? "" : text.toString());
                        }
                    }
                }
                return builder.build(n);
            }
        }

        /** Row {@code r} as the command sees it: its line, or the cells it reads with the rest left empty. */
        private Row rowOf(RecordBatch b, int r) {
            if (inPlace) {
                RowBase split = OldAnalysisAdapter.rowOf(b, r, width, rowBytes);
                if (split != null) return split;
                String whole = OldAnalysisAdapter.lineOf(b, r, width);
                if (whole != null) return new RowBase(whole);
            }
            // The cells as bytes, side by side: a text cell is copied as it lies, and a wide row
            // whose cells the command does not read is mostly tabs, each one byte written rather
            // than a character appended. The row then finds its tabs in one pass over the bytes.
            RowBytes out = rowBytes;
            out.ensure(width);
            int at = 0;
            for (int k = 0; k < width; k++) {
                if (k > 0) {
                    out.ensure(at + 1);
                    out.bytes[at++] = '\t';
                }
                if (shown[k]) {
                    ColumnVector v = b.column(layout[k]);
                    if (!v.isNull(r)) {
                        if (v.holdsText()) {
                            out.ensure(at + v.byteLength(r));
                            at += v.copyBytes(r, out.bytes, at);
                        } else {
                            line.setLength(0);
                            v.appendTo(line, r);
                            at = out.putText(line, at);
                        }
                    }
                }
            }
            return OldAnalysisAdapter.rowOfLine(out.bytes, 0, at, width, out);
        }
    }

    /** An input batch held until the command has answered each of its rows. */
    private static final class Waiting {
        final RecordBatch batch;
        final Row[] outRows;
        final int rows;
        int got = 0;

        Waiting(RecordBatch batch, Row[] outRows) {
            this.batch = batch;
            this.outRows = outRows;
            this.rows = batch.rowCount();
        }

        boolean done() {
            return got == rows;
        }
    }
}
