package org.gorpipe.gornew.oldgor;

import gorsat.Analysis.InferColumnTypes;
import gorsat.Commands.Analysis;
import gorsat.Commands.RowHeader;
import org.gorpipe.gor.model.Row;
import org.gorpipe.gor.model.RowBase;
import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.ExecutionContext;
import org.gorpipe.gornew.api.LinesBatch;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.RowModel;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.api.kernels.Kernels;
import org.gorpipe.gornew.api.kernels.RenderKernel;
import org.gorpipe.gornew.execution.BatchLines;
import org.gorpipe.gornew.line.LineRecordBatch;
import org.gorpipe.gornew.physical.PhysicalPlan;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiFunction;
import java.util.function.Supplier;

/**
 * Bridges any {@code gorsat.Commands.Analysis} (the class used by all 111 old gorpipe pipe
 * commands) into a gornew {@code PhysicalPlan}.
 *
 * Behaviour:
 * <ul>
 *   <li>Pulls batches from {@code input}, materialises each row as an old-engine {@code Row}, and
 *   feeds it through the supplied {@code Analysis} chain.</li>
 *   <li>A trailing capturing {@code SinkAnalysis} collects whatever the chain emits.</li>
 *   <li>Captured rows are repackaged into {@code RecordBatch}es of {@code outBatchSize} rows — the
 *   query's batch size when that is {@link #QUERY_BATCH_SIZE} — and yielded downstream.</li>
 *   <li>On upstream end, {@code securedFinish} is invoked so the chain can flush any buffered
 *   state, and the remainder is emitted as a final batch.</li>
 * </ul>
 *
 * The {@code outputSchema} must match the columns the Analysis chain produces — the caller knows
 * this from the old command's metadata.
 */
public final class OldAnalysisAdapter implements PhysicalPlan {

    /** As the batch size: the one of the query, asked for when it runs. */
    public static final int QUERY_BATCH_SIZE = 0;

    /** How many first rows old gorpipe infers types from, ahead of a command that needs them. */
    public static final int SAMPLE_ROWS =
            Integer.parseInt(System.getProperty("gor.gorfiltering.max_rows_buffered", "10000"));

    /** What old gorpipe takes a NOR row behind: two placeholder columns. */
    static final byte[] NOR_PREFIX = "chrN\t0\t".getBytes(StandardCharsets.UTF_8);

    private static final int[] NONE = new int[0];

    private final PhysicalPlan input;
    private final Supplier<Analysis> analysisFactory;
    private final Schema outputSchema;
    private final List<String> oldHeader;
    private final int[] layout;
    private final int outBatchSize;
    private final boolean nor;
    private final int[] infer;
    private final AtomicLong rowsOutCount = new AtomicLong();

    /**
     * Whether a row's own line can go to old gorpipe as it is: the command sees every column of
     * the input, in the input's order. A line-model batch then already holds the row's text.
     */
    private final boolean wholeLine;

    public OldAnalysisAdapter(PhysicalPlan input, Supplier<Analysis> analysisFactory, Schema outputSchema,
                              List<String> oldHeader, int[] layout, int outBatchSize, boolean nor, int[] infer) {
        this.input = input;
        this.analysisFactory = analysisFactory;
        this.outputSchema = outputSchema;
        this.oldHeader = oldHeader;
        this.layout = layout;
        this.outBatchSize = outBatchSize;
        this.nor = nor;
        this.infer = infer == null ? NONE : infer;
        this.wholeLine = !nor && (layout == null || isIdentity(layout));
    }

    public OldAnalysisAdapter(PhysicalPlan input, Supplier<Analysis> analysisFactory, Schema outputSchema,
                              List<String> oldHeader, int[] layout, int outBatchSize, boolean nor) {
        this(input, analysisFactory, outputSchema, oldHeader, layout, outBatchSize, nor, NONE);
    }

    /** Fed the input's own header, filling batches of {@code outBatchSize} rows. */
    public OldAnalysisAdapter(PhysicalPlan input, Supplier<Analysis> analysisFactory, Schema outputSchema,
                              int outBatchSize) {
        this(input, analysisFactory, outputSchema, null, null, outBatchSize, false);
    }

    /** Fed the input's own header. */
    public OldAnalysisAdapter(PhysicalPlan input, Supplier<Analysis> analysisFactory, Schema outputSchema) {
        this(input, analysisFactory, outputSchema, null, null, QUERY_BATCH_SIZE, false);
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
        return "OldAnalysisAdapter";
    }

    @Override
    public CloseableBatchIterator execute(ExecutionContext ctx) {
        Schema inSchema = input.schema();
        Analysis analysis = analysisFactory.get();
        SinkAnalysis sink = new SinkAnalysis();
        Analysis head = analysis.$bar(sink);
        Ahead inner = new Ahead(input.execute(ctx));
        try {
            head.setRowHeader(typedHeader(rowHeaderOf(inSchema, oldHeader, layout, nor), inner, layout, nor, infer));
            head.securedSetup(null);
        } catch (Throwable e) {
            inner.close();
            throw e;
        }
        int batchRows = outBatchSize > 0 ? outBatchSize : ctx.defaultBatchSize();
        return new BridgeIterator(inner, head, sink, inSchema, ctx.rowModel(), batchRows);
    }

    private final class BridgeIterator implements CloseableBatchIterator {
        private final CloseableBatchIterator inner;
        private final Analysis head;
        private final SinkAnalysis sink;
        private final Schema inSchema;
        private final RowModel model;
        private final int outBatchSize;

        /** Rows old gorpipe has emitted and not yet handed on, from {@code from}. */
        private final ArrayList<Row> pending = new ArrayList<>();
        private int from = 0;
        /** One row of input text at a time, reused. */
        private final StringBuilder line = new StringBuilder();
        /** Where one row's bytes are gathered, reused. */
        private final RowBytes rowBytes = new RowBytes();
        /** Where one output row's bytes are gathered, reused. */
        private final RowBytes outBytes = new RowBytes();
        private boolean upstreamDone = false;
        private boolean finished = false;
        private boolean closed = false;
        /** The batch's rows as lines, laid out a column at a time; made on first use. */
        private BatchLines laidOut;

        BridgeIterator(CloseableBatchIterator inner, Analysis head, SinkAnalysis sink, Schema inSchema,
                       RowModel model, int outBatchSize) {
            this.inner = inner;
            this.head = head;
            this.sink = sink;
            this.inSchema = inSchema;
            this.model = model;
            this.outBatchSize = outBatchSize;
        }

        @Override
        public boolean hasNext() {
            if (closed) return false;
            ensurePending();
            return from < pending.size();
        }

        @Override
        public RecordBatch next() {
            if (!hasNext()) throw new NoSuchElementException();
            int to = Math.min(pending.size(), from + outBatchSize);
            RecordBatch batch = buildBatch(pending, from, to, outputSchema, model, outBytes);
            from = to;
            rowsOutCount.addAndGet(batch.rowCount());
            return batch;
        }

        @Override
        public void close() {
            if (closed) return;
            closed = true;
            try {
                if (!finished) {
                    head.securedFinish(null);
                    finished = true;
                }
            } finally {
                inner.close();
            }
        }

        private void ensurePending() {
            if (from > 0 && pending.size() - from < outBatchSize) {
                // Drop what was handed on before more is added; fewer than a batch remain.
                pending.subList(0, from).clear();
                from = 0;
            }
            while (pending.size() - from < outBatchSize && !upstreamDone) {
                // A command with all the rows it wants (FIRST, UNTIL) is asked for no more.
                if (!head.wantsNoMore() && inner.hasNext()) {
                    RecordBatch b = inner.next();
                    // The rows are copied out as text, so the batch is done with once they are fed
                    // in; under the Arrow model it holds memory that has to be given back.
                    try {
                        if (!feedLaidOut(b)) {
                            for (int r = 0; r < b.rowCount() && !head.wantsNoMore(); r++) {
                                head.process(toOldRow(b, r, inSchema, line, rowBytes));
                            }
                        }
                    } finally {
                        b.close();
                    }
                    sink.drainTo(pending);
                } else {
                    upstreamDone = true;
                    if (!finished) {
                        head.securedFinish(null);
                        finished = true;
                        sink.drainTo(pending);
                    }
                }
            }
            if (from >= pending.size() && upstreamDone && !finished) {
                head.securedFinish(null);
                finished = true;
                sink.drainTo(pending);
            }
        }

        /**
         * Feeds a batch's rows to old gorpipe from lines laid out a column at a time, the whole
         * batch at once: one pass over each column rather than every column asked about every
         * row. False, having fed nothing, for a batch that already keeps its rows as lines — each
         * of those is the row's text as it is — or one with a column that cannot be laid out so.
         */
        private boolean feedLaidOut(RecordBatch b) {
            if (b.rowCount() == 0) return true;
            int n = layout == null ? inSchema.size() : layout.length;
            if (wholeLine && lineOf(b, 0, n) != null) return false;
            ColumnVector[] cols = new ColumnVector[n];
            for (int c = 0; c < n; c++) {
                int src = layout == null ? c : layout[c];
                cols[c] = src >= 0 ? b.column(src) : null;
            }
            if (laidOut == null) {
                laidOut = new BatchLines(model.kernel(RenderKernel.class).orElseGet(Kernels::genericRender));
            }
            if (!laidOut.lay(cols, b.rowCount(), nor ? NOR_PREFIX : null)) return false;
            byte[] bytes = laidOut.bytes();
            for (int r = 0; r < b.rowCount() && !head.wantsNoMore(); r++) {
                int start = laidOut.rowStart(r);
                head.process(new RowBase(new String(bytes, start, laidOut.rowEnd(r) - start, StandardCharsets.UTF_8)));
            }
            return true;
        }
    }

    /** One row as old gorpipe text, laid out to the header the command was described with. */
    private Row toOldRow(RecordBatch batch, int r, Schema inSchema, StringBuilder sb, RowBytes out) {
        if (wholeLine) {
            RowBase whole = rowOf(batch, r, layout == null ? inSchema.size() : layout.length, out);
            if (whole != null) return whole;
        }
        // The row's cells as bytes, side by side, decoded once: a column holding text hands its
        // bytes over as they are, where appending it to a builder went a character at a time.
        int at = 0;
        // Old gorpipe takes a NOR row behind two placeholder columns.
        if (nor) at = out.putText("chrN\t0\t", at);
        int n = layout == null ? inSchema.size() : layout.length;
        for (int c = 0; c < n; c++) {
            if (c > 0) {
                out.ensure(at + 1);
                out.bytes[at] = '\t';
                at++;
            }
            int src = layout == null ? c : layout[c];
            if (src >= 0) {
                ColumnVector v = batch.column(src);
                if (!v.isNull(r)) {
                    if (v.holdsText()) {
                        out.ensure(at + v.byteLength(r));
                        at += v.copyBytes(r, out.bytes, at);
                    } else {
                        sb.setLength(0);
                        v.appendTo(sb, r);
                        at = out.putText(sb, at);
                    }
                }
            }
        }
        return new RowBase(new String(out.bytes, 0, at, StandardCharsets.UTF_8));
    }

    /**
     * Rows {@code from} until {@code to} of the ones old gorpipe emitted, as a batch of the
     * query's row model.
     *
     * Each cell goes in as the text old gorpipe wrote, and the model keeps that text for a column
     * it types as a number — so a decimal spelled 1.00 is written back as 1.00, as old gorpipe
     * would, and an empty cell stays empty. A row old gorpipe keeps as one line of text hands its
     * other cells over as slices of that line, without a String for each.
     */
    private RecordBatch buildBatch(List<Row> rows, int from, int to, Schema schema, RowModel model, RowBytes out) {
        int n = to - from;
        int ncols = schema.size();
        // A NOR row has the two placeholder columns in front.
        int skip = nor ? 2 : 0;
        try (RowModel.BatchBuilder builder = model.newBuilder(schema, n)) {
            if (!nor) {
                // Most rows go in as their lines: room for all of them at once.
                long bytes = 0;
                for (int i = 0; i < n; i++) {
                    if (rows.get(from + i) instanceof RowBase row) bytes += row.getAllCols().length();
                }
                builder.expectLineBytes(bytes);
            }
            for (int i = 0; i < n; i++) {
                Row any = rows.get(from + i);
                if (any instanceof RowBase row && !nor && appendWhole(builder, i, row, ncols, out)) {
                    // Taken as one line.
                    continue;
                }
                if (any instanceof RowBase row) {
                    CharSequence text = row.getAllCols();
                    int col = 0;
                    // Chrom and Pos are taken from the row itself: a command may move a row (PILEUP
                    // sets its pos), and the line is not rewritten when it does.
                    if (!nor && ncols >= 2) {
                        builder.setFromText(0, i, row.chr);
                        builder.setFromText(1, i, Integer.toString(row.pos));
                        col = 2;
                    }
                    for (; col < ncols; col++) {
                        int c = col + skip;
                        int start = c == 0 ? 0 : row.sa(c - 1) + 1;
                        builder.setFromText(col, i, text, start, row.sa(c));
                    }
                } else {
                    for (int col = 0; col < ncols; col++) {
                        CharSequence cell;
                        if (nor) cell = any.colAsString(col + 2);
                        else if (col == 0) cell = any.chr;
                        else if (col == 1) cell = Integer.toString(any.pos);
                        else cell = any.colAsString(col);
                        builder.setFromText(col, i, cell == null ? "" : cell.toString());
                    }
                }
            }
            return builder.build(n);
        }
    }

    /**
     * Hands an output row to the builder as one line, when the line is the row exactly: as many
     * cells as the schema, ASCII, and Chrom and Pos spelled as the row has them — a command may
     * move a row (PILEUP sets its pos) without rewriting its line. False, having written nothing,
     * otherwise, and the row is written a cell at a time.
     */
    static boolean appendWhole(RowModel.BatchBuilder builder, int i, RowBase row, int ncols, RowBytes out) {
        if (ncols < 2 || row.numCols() != ncols) return false;
        CharSequence text = row.getAllCols();
        int[] sa = row.getSplitArray();
        int len = text.length();
        if (sa[ncols - 1] != len) return false;
        String chr = row.chr;
        if (sa[0] != chr.length()) return false;
        out.ensure(len);
        byte[] bytes = out.bytes;
        for (int k = 0; k < len; k++) {
            char ch = text.charAt(k);
            if (ch > 0x7f) return false;
            bytes[k] = (byte) ch;
        }
        for (int k = 0; k < sa[0]; k++) {
            if (bytes[k] != chr.charAt(k)) return false;
        }
        // Pos as Integer.toString(row.pos) spells it: digits, no sign, no leading zero.
        int posFrom = sa[0] + 1;
        int posTo = sa[1];
        if (posTo <= posFrom || row.pos < 0 || (posTo - posFrom > 1 && bytes[posFrom] == '0')) return false;
        long value = 0L;
        for (int k = posFrom; k < posTo; k++) {
            int d = bytes[k] - '0';
            if (d < 0 || d > 9 || k - posFrom > 10) return false;
            value = value * 10 + d;
        }
        if (value != row.pos) return false;
        if (out.ends.length < ncols) out.ends = new int[ncols];
        System.arraycopy(sa, 0, out.ends, 0, ncols);
        return builder.appendLine(i, bytes, 0, out.ends, 0);
    }

    /** The header the command sees: the one it was described with, typed from the input. */
    public static RowHeader rowHeaderOf(Schema schema, List<String> oldHeader, int[] layout, boolean nor) {
        int n = layout == null ? schema.size() : layout.length;
        int shift = nor ? 2 : 0;
        String[] names = new String[n + shift];
        String[] types = new String[n + shift];
        if (nor) {
            names[0] = "ChromNOR";
            names[1] = "PosNOR";
            types[0] = "S";
            types[1] = "I";
        }
        for (int i = 0; i < n; i++) {
            int src = layout == null ? i : layout[i];
            names[i + shift] = layout == null ? schema.field(i).name() : oldHeader.get(i);
            types[i + shift] = src < 0 ? "S" : typeCode(schema.field(src).type());
        }
        return new RowHeader(names, types);
    }

    /** Old gorpipe's code for a type. */
    static String typeCode(DataType t) {
        return switch (t) {
            case INT -> "I";
            case LONG -> "L";
            case DOUBLE -> "D";
            case BOOLEAN -> "B";
            default -> "S";
        };
    }

    /** Whether {@code layout} takes every column from where it already is. */
    public static boolean isIdentity(int[] layout) {
        for (int i = 0; i < layout.length; i++) {
            if (layout[i] != i) return false;
        }
        return true;
    }

    /**
     * Row {@code r} as old gorpipe's row of the line the batch already holds, or null when it
     * holds none.
     *
     * The batch knows where each of the line's cells ends, so the row is given them rather than
     * finding its tabs again, which was a quarter of what an old command cost to feed; rows of one
     * chromosome share its name. The offsets are the String's only when every byte of the line is
     * one character of it, which is so exactly when the two are as long: a UTF-8 sequence of
     * several bytes makes fewer characters, and no byte makes more than one. Otherwise the row
     * finds its tabs itself, as before.
     */
    static RowBase rowOf(RecordBatch batch, int r, int width, RowBytes cache) {
        byte[] block;
        int from;
        int to;
        if (batch instanceof LineRecordBatch b && b.schema().size() == width && width > 0) {
            block = b.block();
            from = b.rowStart(r);
            to = b.rowEnd(r);
        } else if (batch instanceof LinesBatch h && h.hasLines() && h.schema().size() == width && width > 0) {
            block = h.lines();
            from = h.rowStart(r);
            to = h.cellEnd(width - 1, r);
        } else {
            return null;
        }
        String text = new String(block, from, to - from, StandardCharsets.UTF_8);
        if (text.length() != to - from || width < 2) return new RowBase(text);
        int[] sa = new int[width];
        for (int c = 0; c < width - 1; c++) {
            sa[c] = (batch instanceof LineRecordBatch b ? b.cellEnd(c, r) : ((LinesBatch) batch).cellEnd(c, r)) - from;
        }
        sa[width - 1] = to - from;
        String chr = cache.chr;
        if (chr == null || chr.length() != sa[0] || !text.regionMatches(0, chr, 0, sa[0])) {
            chr = text.substring(0, sa[0]);
            cache.chr = chr;
        }
        RowBase row = new RowBase(chr, 0, text, sa, null);
        row.pos = row.colAsInt(1);
        return row;
    }

    /**
     * Row {@code r} as the line the batch already holds, or null when it holds none.
     *
     * A line-model batch keeps each row's cells next to each other, tabs between, as one span of
     * bytes; decoding that span is the row's text, made once rather than cell by cell. Anything
     * else — another model, or a batch whose columns are not all of that line — has no line.
     */
    public static String lineOf(RecordBatch batch, int r, int width) {
        if (batch instanceof LineRecordBatch b && b.schema().size() == width) {
            int from = b.rowStart(r);
            return new String(b.block(), from, b.rowEnd(r) - from, StandardCharsets.UTF_8);
        }
        // A heap or Arrow batch read from text that nothing has rewritten keeps its lines too.
        if (batch instanceof LinesBatch h && h.hasLines() && h.schema().size() == width && width > 0) {
            int from = h.rowStart(r);
            return new String(h.lines(), from, h.cellEnd(width - 1, r) - from, StandardCharsets.UTF_8);
        }
        return null;
    }

    /**
     * The header a command is set up with, {@code base}, with the types of the {@code infer}
     * columns — given as positions in the described header — worked out as old gorpipe works them
     * out: by the same code, from the same first rows.
     *
     * Old gorpipe infers the types of every column whose type is not known ahead of a command that
     * needs types, such as CALC; a column gornew only assumes to be text, as one made by an old
     * command or read from a file with no types line, is given the type old gorpipe would infer,
     * so a CALC column of numbers is still a number to the CALC after it. The rows read for this
     * are put back in front of the input.
     */
    public static RowHeader typedHeader(RowHeader base, Ahead in, int[] layout, boolean nor, int[] infer) {
        if (infer.length == 0) return base;
        int shift = nor ? 2 : 0;
        StringBuilder line = new StringBuilder();
        Row[] sample = in.sample(SAMPLE_ROWS, (b, r) -> {
            line.setLength(0);
            if (nor) line.append("chrN\t0");
            for (int k = 0; k < layout.length; k++) {
                if (k > 0 || nor) line.append('\t');
                if (layout[k] >= 0) {
                    ColumnVector v = b.column(layout[k]);
                    if (!v.isNull(r)) v.appendTo(line, r);
                }
            }
            return new RowBase(line.toString());
        });
        if (sample.length == 0) return base;
        InferColumnTypes inferral = new InferColumnTypes();
        inferral.setRowHeader(base);
        int[] toSet = new int[infer.length];
        for (int i = 0; i < infer.length; i++) toSet[i] = infer[i] + shift;
        inferral.colsToSet_$eq(toSet);
        inferral.analyzeColumnTypes(sample, sample.length);
        String[] types = inferral.columnTypes();
        if (types == null || types.length != base.columnNames().length) return base;
        return new RowHeader(base.columnNames(), types);
    }

    /** An input, with the batches read for a sample of its rows put back in front of it. */
    public static final class Ahead implements CloseableBatchIterator {
        private final CloseableBatchIterator in;
        private final ArrayDeque<RecordBatch> read = new ArrayDeque<>();

        public Ahead(CloseableBatchIterator in) {
            this.in = in;
        }

        /** Up to {@code rows} of the first rows, each as {@code rowOf} makes it from its batch and position. */
        public Row[] sample(int rows, BiFunction<RecordBatch, Integer, Row> rowOf) {
            List<Row> out = new ArrayList<>();
            while (out.size() < rows && in.hasNext()) {
                RecordBatch b = in.next();
                read.add(b);
                for (int r = 0; r < b.rowCount() && out.size() < rows; r++) out.add(rowOf.apply(b, r));
            }
            return out.toArray(new Row[0]);
        }

        @Override
        public boolean hasNext() {
            return !read.isEmpty() || in.hasNext();
        }

        @Override
        public RecordBatch next() {
            return !read.isEmpty() ? read.poll() : in.next();
        }

        @Override
        public void close() {
            while (!read.isEmpty()) read.poll().close();
            in.close();
        }
    }

    /**
     * Where each column of {@code described} is in {@code input}: its position, or -1 when the
     * column is no longer there. Names match exactly, each input column used once.
     */
    public static int[] layout(List<String> described, Schema input) {
        boolean[] taken = new boolean[input.size()];
        int[] out = new int[described.size()];
        for (int k = 0; k < described.size(); k++) {
            int j = 0;
            while (j < input.size() && (taken[j] || !input.field(j).name().equals(described.get(k)))) j++;
            if (j < input.size()) {
                taken[j] = true;
                out[k] = j;
            } else {
                out[k] = -1;
            }
        }
        return out;
    }
}
