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
import org.gorpipe.gornew.physical.SelectionVectorBatch;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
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

    /**
     * How many output batches are built at once, across every bridged command: {@code
     * gornew.oldgor.buildThreads}, by default half the processors, between two and eight.
     */
    static final int BUILD_THREADS = Integer.getInteger("gornew.oldgor.buildThreads",
            Math.max(2, Math.min(8, Runtime.getRuntime().availableProcessors() / 2)));

    /**
     * How many output batches an iterator keeps in hand ahead of its consumer, built or being
     * built, while the command goes on with the input.
     */
    static final int BUILD_AHEAD = Integer.getInteger("gornew.oldgor.buildAhead", 2);

    /**
     * The fewest rows a run of input rows handed on untouched goes on as a selection of the input
     * batch, unless the run is all the command emitted for it: a shorter one is written into the
     * output batch with the rows around it. A command that puts rows of its own between the input's rows, as
     * MERGE does, would otherwise hand on a batch for every few rows, each costing what a whole
     * batch does.
     */
    static final int MIN_PASSED_RUN = Integer.getInteger("gornew.oldgor.minPassedRun", 64);

    /**
     * The shared pool output batches are built on. Its tasks never wait on anything — rows in, a
     * batch out — so bridged commands sharing it cannot deadlock each other, however they are
     * nested, only queue behind each other.
     */
    private static final ExecutorService BUILD_POOL = Executors.newFixedThreadPool(BUILD_THREADS, task -> {
        Thread t = new Thread(task, "gornew-oldgor-build-" + BuildThreads.NEXT.incrementAndGet());
        t.setDaemon(true);
        return t;
    });

    private static final class BuildThreads {
        static final AtomicInteger NEXT = new AtomicInteger();
    }

    /** Each pool thread's row bytes, reused from one batch to the next. */
    private static final ThreadLocal<RowBytes> BUILD_BYTES = ThreadLocal.withInitial(RowBytes::new);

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
        return new BridgeIterator(inner, head, sink, inSchema, ctx.rowModel(), batchRows,
                wholeLine && sameTypes(inSchema, outputSchema));
    }

    private final class BridgeIterator implements CloseableBatchIterator {
        private final CloseableBatchIterator inner;
        private final Analysis head;
        private final SinkAnalysis sink;
        private final Schema inSchema;
        private final RowModel model;
        private final int outBatchSize;
        /** Whether a row the command hands on untouched can go out as the input's own row. */
        private final boolean passThrough;

        /**
         * What old gorpipe has emitted and not yet handed on, in order: rows to be written into a
         * batch, and batches of input rows it handed on untouched ({@link Passed}).
         */
        private final ArrayDeque<Object> pending = new ArrayDeque<>();
        /** How many rows {@link #pending} holds. */
        private int pendingRows = 0;
        /**
         * The output batches cut from {@link #pending}, in order: built, or being built on the
         * shared pool while the command goes on with the input.
         */
        private final ArrayDeque<CompletableFuture<RecordBatch>> ready = new ArrayDeque<>();
        /** Whether the last batch cut into {@link #ready} went to the pool to be built. */
        private boolean lastCutBuilding = false;
        /** How many output batches have been handed on. */
        private int served = 0;
        /** One row of input text at a time, reused. */
        private final StringBuilder line = new StringBuilder();
        /** Where one row's bytes are gathered, reused. */
        private final RowBytes rowBytes = new RowBytes();
        /** Where one output row's bytes are gathered, for a batch built on this thread. */
        private final RowBytes outBytes = new RowBytes();
        /** The rows the batch being fed was handed to the command as, while pass-through is on. */
        private final FedRows fed = new FedRows();
        private boolean upstreamDone = false;
        private boolean finished = false;
        private boolean closed = false;
        /** The batch's rows as lines, laid out a column at a time; made on first use. */
        private BatchLines laidOut;

        BridgeIterator(CloseableBatchIterator inner, Analysis head, SinkAnalysis sink, Schema inSchema,
                       RowModel model, int outBatchSize, boolean passThrough) {
            this.inner = inner;
            this.head = head;
            this.sink = sink;
            this.inSchema = inSchema;
            this.model = model;
            this.outBatchSize = outBatchSize;
            this.passThrough = passThrough;
        }

        @Override
        public boolean hasNext() {
            if (closed) return false;
            fill();
            return !ready.isEmpty();
        }

        @Override
        public RecordBatch next() {
            if (!hasNext()) throw new NoSuchElementException();
            RecordBatch batch = await(ready.pollFirst());
            served++;
            rowsOutCount.addAndGet(batch.rowCount());
            return batch;
        }

        /**
         * Cuts output batches from what the command has emitted until {@link #BUILD_AHEAD} are in
         * hand or there is nothing more. Each is built on the shared pool, so the command goes on
         * with the next input while the batches before it are being built.
         */
        private void fill() {
            while (ready.size() < BUILD_AHEAD) {
                // Going on with the input is worth it only while a batch is being built to overlap
                // with: a batch of input rows handed on as it is needs no building, and reading on
                // past it would hold another input batch for nothing.
                // Nor is it before the first batch has been asked for: a query that wants one batch
                // and stops is served it as it would have been, without reading ahead of itself.
                if (!ready.isEmpty() && (!lastCutBuilding || served == 0)) return;
                ensurePending();
                if (pending.isEmpty()) return;
                ready.addLast(cut());
            }
        }

        /**
         * The next output batch from the front of {@link #pending}: a batch of input rows handed
         * on untouched as it is, or the rows up to the next such batch, at most a batch of them.
         *
         * The rows are built into a batch on the shared pool, unless nothing is left to overlap
         * the building with — the input is done and no batch is ahead of this one — when they are
         * built here: a command that emits one batch, or a query that stops after one, starts no
         * thread.
         */
        private CompletableFuture<RecordBatch> cut() {
            lastCutBuilding = false;
            if (pending.peekFirst() instanceof Passed p) {
                pending.pollFirst();
                pendingRows -= p.batch.rowCount();
                return CompletableFuture.completedFuture(p.batch);
            }
            ArrayList<Row> rows = new ArrayList<>(Math.min(outBatchSize, pendingRows));
            while (rows.size() < outBatchSize && pending.peekFirst() instanceof Row r) {
                rows.add(r);
                pending.pollFirst();
            }
            pendingRows -= rows.size();
            // Built here when nothing would overlap the building: the first batch, which a query
            // stopping after one waits for at once; the last, when the input is done and no batch
            // is ahead of it; and rows up to a batch handed on untouched, past which nothing is read.
            boolean nothingToOverlap = ready.isEmpty() && (served == 0 || upstreamDone)
                    || pending.peekFirst() instanceof Passed;
            if (nothingToOverlap) {
                return CompletableFuture.completedFuture(
                        buildBatch(rows, 0, rows.size(), outputSchema, model, outBytes));
            }
            lastCutBuilding = true;
            return CompletableFuture.supplyAsync(
                    () -> buildBatch(rows, 0, rows.size(), outputSchema, model, BUILD_BYTES.get()), BUILD_POOL);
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
                try {
                    // Batches being built are waited for, not interrupted, and closed: under the
                    // Arrow model a batch nobody closes holds buffers that fail the query.
                    for (CompletableFuture<RecordBatch> f : ready) {
                        try {
                            f.join().close();
                        } catch (CompletionException ignored) {
                            // A batch that failed to build holds nothing.
                        }
                    }
                    ready.clear();
                    for (Object o : pending) {
                        if (o instanceof Passed p) p.batch.close();
                    }
                    pending.clear();
                } finally {
                    inner.close();
                }
            }
        }

        private void ensurePending() {
            // Reading stops once a batch of input rows is waiting to go on as it is: reading on to
            // fill a batch of rows would hold every input batch a few rows were selected from.
            while (pendingRows < outBatchSize && !upstreamDone && !(pending.peekLast() instanceof Passed)) {
                // A command with all the rows it wants (FIRST, UNTIL) is asked for no more.
                if (!head.wantsNoMore() && inner.hasNext()) {
                    RecordBatch b = inner.next();
                    // The rows are copied out as text, so the batch is done with once they are fed
                    // in, unless the command handed some of them on untouched; under the Arrow model
                    // it holds memory that has to be given back.
                    boolean kept = false;
                    try {
                        fed.reset(passThrough ? b.rowCount() : 0);
                        if (!feedLaidOut(b)) {
                            for (int r = 0; r < b.rowCount() && !head.wantsNoMore(); r++) {
                                Row row = toOldRow(b, r, inSchema, line, rowBytes);
                                if (passThrough) fed.add(row);
                                head.process(row);
                            }
                        }
                        kept = take(b);
                    } finally {
                        fed.reset(0);
                        if (!kept) b.close();
                    }
                } else {
                    upstreamDone = true;
                    if (!finished) {
                        head.securedFinish(null);
                        finished = true;
                        take(null);
                    }
                }
            }
            if (pending.isEmpty() && upstreamDone && !finished) {
                head.securedFinish(null);
                finished = true;
                take(null);
            }
        }

        /**
         * Moves what the command emitted into {@link #pending}. The runs of rows that are rows of
         * {@code fedFrom} — the batch just fed, when there is one — handed on untouched and in
         * order go as that batch's own rows, a selection of it when some were left out, rather
         * than being written into a new batch. True when such a run was found, and the batch is
         * then closed by whoever takes the last of them.
         */
        private boolean take(RecordBatch fedFrom) {
            int n = sink.size();
            if (n == 0) return false;
            if (fedFrom == null || fed.count == 0) {
                for (int i = 0; i < n; i++) pending.addLast(sink.get(i));
                pendingRows += n;
                sink.clear();
                return false;
            }
            List<int[]> runs = null;
            int[] sel = null;
            int selN = 0;
            int last = -1;
            // A run that is all the command emitted goes on as a selection however short: there
            // are no rows of its own to write it in with.
            int minRun = MIN_PASSED_RUN;
            for (int i = 0; i < n; i++) {
                Row r = sink.get(i);
                int at = fed.indexOfUntouched(r, last + 1);
                if (at > last) {
                    if (sel == null) sel = new int[fed.count];
                    sel[selN++] = at;
                    last = at;
                    continue;
                }
                if (selN > 0) {
                    runs = endRun(runs, sel, selN, selN < n ? minRun : 0, i);
                    selN = 0;
                }
                pending.addLast(r);
                pendingRows++;
            }
            if (selN > 0) runs = endRun(runs, sel, selN, selN < n ? minRun : 0, n);
            sink.clear();
            if (runs == null) return false;
            // A command that only renames columns (RENAME) hands on rows of the input's types under
            // names of its own.
            boolean renamed = !fedFrom.schema().fields().equals(outputSchema.fields());
            // The marks become batches now that it is known how many share the input batch.
            SharedBatch shared = runs.size() == 1 ? null : new SharedBatch(fedFrom, runs.size());
            int size = pending.size();
            for (int k = 0; k < size; k++) {
                Object o = pending.pollFirst();
                if (o instanceof RunMark m) {
                    int[] rows = runs.get(m.run);
                    if (shared == null && rows.length == fedFrom.rowCount() && isIdentity(rows)) {
                        o = new Passed(fedFrom);
                    } else {
                        RecordBatch parent = shared == null ? fedFrom : shared.holder();
                        o = new Passed(SelectionVectorBatch.of(parent, rows, rows.length));
                    }
                    if (renamed) o = new Passed(new Renamed(((Passed) o).batch, outputSchema));
                }
                pending.addLast(o);
            }
            return true;
        }

        /**
         * Puts the run of {@code selN} untouched rows that ends before the sink's row {@code end}
         * into {@link #pending}: as a mark for a selection of the fed batch, or, shorter than
         * {@code minRun}, as the rows themselves, to be written into a batch with those around
         * them. The runs marked so far, with this one if it was.
         */
        private List<int[]> endRun(List<int[]> runs, int[] sel, int selN, int minRun, int end) {
            pendingRows += selN;
            if (selN < minRun) {
                for (int i = end - selN; i < end; i++) pending.addLast(sink.get(i));
                return runs;
            }
            if (runs == null) runs = new ArrayList<>();
            runs.add(selN == sel.length ? sel : java.util.Arrays.copyOf(sel, selN));
            pending.addLast(new RunMark(runs.size() - 1));
            return runs;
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
            int width = nor ? n + 2 : n;
            for (int r = 0; r < b.rowCount() && !head.wantsNoMore(); r++) {
                Row row = rowOfLine(bytes, laidOut.rowStart(r), laidOut.rowEnd(r), width, rowBytes);
                if (passThrough) fed.add(row);
                head.process(row);
            }
            return true;
        }
    }

    /**
     * The batch, once built; a failure to build it is thrown as it was thrown on the pool, as it
     * would have been had the batch been built on the caller's thread.
     */
    private static RecordBatch await(CompletableFuture<RecordBatch> f) {
        try {
            return f.join();
        } catch (CompletionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException r) throw r;
            if (cause instanceof Error err) throw err;
            throw new IllegalStateException("Building a batch of old gorpipe's rows failed", cause);
        }
    }

    /** Whether the two have as many columns, of the same types. */
    static boolean sameTypes(Schema a, Schema b) {
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) {
            if (a.field(i).type() != b.field(i).type()) return false;
        }
        return true;
    }

    /** A batch under the column names of another schema of the same types; closing it closes it. */
    private record Renamed(RecordBatch batch, Schema schema) implements RecordBatch {
        @Override
        public int rowCount() {
            return batch.rowCount();
        }

        @Override
        public List<ColumnVector> columns() {
            return batch.columns();
        }

        @Override
        public void close() {
            batch.close();
        }
    }

    /** A batch of input rows the command handed on untouched, ready to go out as it is. */
    private record Passed(RecordBatch batch) {}

    /** Where a run of untouched input rows goes in the output, until it is made a batch. */
    private record RunMark(int run) {}

    /**
     * An input batch several runs of untouched rows are selected from: each run's view closes one
     * holder of its own, and the batch is closed with the last of them.
     */
    private static final class SharedBatch {
        private final RecordBatch batch;
        private int holders;

        SharedBatch(RecordBatch batch, int holders) {
            this.batch = batch;
            this.holders = holders;
        }

        /** The batch, for one of its holders: closing it lets go of that holder. */
        RecordBatch holder() {
            return new RecordBatch() {
                private boolean closed;

                @Override
                public Schema schema() {
                    return batch.schema();
                }

                @Override
                public int rowCount() {
                    return batch.rowCount();
                }

                @Override
                public List<ColumnVector> columns() {
                    return batch.columns();
                }

                @Override
                public void close() {
                    if (closed) return;
                    closed = true;
                    if (--holders == 0) batch.close();
                }
            };
        }
    }

    /**
     * The rows one input batch was handed to the command as, and what each was when handed over,
     * so a row it hands back can be told to be one of them, untouched. Looked up by identity: a
     * command emitting rows it made never matches, and costs a probe of a small table each.
     */
    static final class FedRows {
        private Row[] rows = new Row[0];
        private CharSequence[] text = new CharSequence[0];
        private int[][] splits = new int[0][];
        private String[] chrs = new String[0];
        private int[] poss = new int[0];
        int count;
        /** Open addressing over identity hash codes: slot to row index + 1, 0 for empty. */
        private int[] table = new int[0];
        private int mask;

        void reset(int capacity) {
            if (count > 0) {
                java.util.Arrays.fill(rows, 0, count, null);
                java.util.Arrays.fill(text, 0, count, null);
                java.util.Arrays.fill(splits, 0, count, null);
                java.util.Arrays.fill(chrs, 0, count, null);
                java.util.Arrays.fill(table, 0);
            }
            count = 0;
            if (capacity > rows.length) {
                rows = new Row[capacity];
                text = new CharSequence[capacity];
                splits = new int[capacity][];
                chrs = new String[capacity];
                poss = new int[capacity];
                table = new int[Integer.highestOneBit(Math.max(4, capacity)) * 4];
                mask = table.length - 1;
            }
        }

        void add(Row row) {
            if (!(row instanceof RowBase rb) || count == rows.length) return;
            int i = count++;
            rows[i] = row;
            text[i] = rb.getAllCols();
            splits[i] = rb.getSplitArray();
            chrs[i] = rb.chr;
            poss[i] = rb.pos;
            int slot = mix(System.identityHashCode(row)) & mask;
            while (table[slot] != 0) slot = (slot + 1) & mask;
            table[slot] = i + 1;
        }

        /**
         * Which handed-over row {@code row} is, at {@code from} or after, when it is one and is as
         * it was handed over: the same text, cell ends, chromosome and position. -1 otherwise.
         */
        int indexOfUntouched(Row row, int from) {
            if (count == 0 || !(row instanceof RowBase rb)) return -1;
            int i;
            if (from < count && rows[from] == row) {
                i = from;
            } else {
                i = -1;
                int slot = mix(System.identityHashCode(row)) & mask;
                for (int e; (e = table[slot]) != 0; slot = (slot + 1) & mask) {
                    if (rows[e - 1] == row) {
                        i = e - 1;
                        break;
                    }
                }
                if (i < from) return -1;
            }
            boolean untouched = rb.getAllCols() == text[i] && rb.getSplitArray() == splits[i]
                    && rb.chr == chrs[i] && rb.pos == poss[i];
            return untouched ? i : -1;
        }

        private static int mix(int h) {
            h *= 0x9E3779B9;
            return h ^ (h >>> 16);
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
        // The tabs are found in one pass over the bytes, not the two a row makes over its text; a
        // cell that holds a tab or a character past ASCII leaves the row to find them itself.
        return rowOfLine(out.bytes, 0, at, nor ? n + 2 : n, out);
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
        byte[] bytes;
        if (text instanceof String s) {
            // One pass, which for a String of one-byte characters is a check and a copy; the
            // bytes are as many as the characters exactly when every character is ASCII.
            // A new array per row on purpose: the JDK's vectorised encoder is about 3x faster
            // than checking and copying into the reused buffer (putAscii), and end to end the
            // reused buffer cost 2-3% more CPU on wide rows for 8% less allocation, all of it
            // short-lived garbage that a young collection frees almost for nothing.
            bytes = s.getBytes(StandardCharsets.UTF_8);
            if (bytes.length != len) return false;
        } else {
            if (!out.putAscii(text, len)) return false;
            bytes = out.bytes;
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
        return rowWithSplits(text, sa, cache);
    }

    /**
     * The line of bytes {@code from} to {@code to} as a row of {@code width} columns, its tabs found
     * in one pass over the bytes rather than the two a row makes over its text, which on wide rows
     * was a quarter of what an old command cost to feed. A line whose bytes are not each one
     * character, or that has another number of columns, finds its tabs itself.
     */
    static RowBase rowOfLine(byte[] bytes, int from, int to, int width, RowBytes cache) {
        String text = new String(bytes, from, to - from, StandardCharsets.UTF_8);
        if (text.length() != to - from || width < 2) return new RowBase(text);
        int[] sa = new int[width];
        int c = 0;
        for (int i = from; i < to; i++) {
            if (bytes[i] == '\t') {
                if (c == width - 1) return new RowBase(text);
                sa[c++] = i - from;
            }
        }
        if (c != width - 1) return new RowBase(text);
        sa[width - 1] = to - from;
        return rowWithSplits(text, sa, cache);
    }

    /**
     * A row of {@code text}, whose tabs are at {@code sa} with its length last; rows of one
     * chromosome share its name.
     */
    static RowBase rowWithSplits(String text, int[] sa, RowBytes cache) {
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
