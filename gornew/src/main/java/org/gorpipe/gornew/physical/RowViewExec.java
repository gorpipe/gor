package org.gorpipe.gornew.physical;

import org.gorpipe.gor.model.Row;
import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.ExecutionContext;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.RowModel;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.api.kernels.CopyKernel;
import org.gorpipe.gornew.api.kernels.Kernels;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

/**
 * Runs a row-at-a-time command over batches that stay columnar.
 *
 * The command is handed a {@link RowView} per row — the columns it reads, and the row's id — and
 * whatever rows it hands back are traced to the batch row they came from. Nothing about the data
 * changes form: the batches the command saw are the batches that go on.
 *
 * It suits commands that pass rows on rather than make new ones, and there are two shapes of
 * those. A filter, WHERE or TOP, keeps some rows of each batch in order, so its result is a
 * selection over that same batch — no row is copied at all. A reordering, SORT, may hand rows
 * back in any order and from any batch it has seen, so those batches are kept and the rows
 * gathered into new ones; a batch is let go as soon as every row of it has been handed back,
 * which keeps a windowed sort's memory to its window.
 */
public final class RowViewExec implements PhysicalPlan {

    /** A command that takes rows one at a time and passes some of them on. */
    public interface RowStep extends AutoCloseable {
        void process(Row row);

        /** Whether the command has all the rows it wants — TOP after its n-th. */
        boolean wantsNoMore();

        /** No more rows are coming. */
        void finish();

        /** The rows it has passed on since the last call, in order. */
        List<Row> drain();

        @Override
        void close();
    }

    /** Rows per output batch, as configured when this step was planned. */

    private final PhysicalPlan input;
    private final int[] cols;
    private final String label;
    private final String viewHeader;
    private final Function<List<Row>, RowStep> steps;
    private final int sampleRows;
    private final boolean filter;
    private final AtomicLong rowsOut = new AtomicLong();

    /**
     * @param cols       the input columns the command is shown, Chrom and Pos first
     * @param viewHeader those columns' names and the id's, tab-separated, as the command was built
     *                   against
     * @param steps      makes the command, given views of the first rows — up to
     *                   {@code sampleRows} of them — for a command that needs to see data before
     *                   it can be set up, as one whose column types have to be found out does
     * @param sampleRows how many rows to show the command first; 0 for none, which also means
     *                   nothing is read before the command asks for it
     * @param filter     whether the command keeps rows of each batch in order, rather than
     *                   handing them back in an order of its own
     */
    public RowViewExec(PhysicalPlan input, int[] cols, String label, String viewHeader,
                       Function<List<Row>, RowStep> steps, int sampleRows, boolean filter) {
        this.input = input;
        this.cols = cols.clone();
        this.label = label;
        this.viewHeader = viewHeader;
        this.steps = steps;
        this.sampleRows = sampleRows;
        this.filter = filter;
    }

    /** The columns the command sees, as it sees them. */
    public String viewHeader() {
        return viewHeader;
    }

    @Override
    public Schema schema() {
        return input.schema();
    }

    @Override
    public List<PhysicalPlan> children() {
        return List.of(input);
    }

    @Override
    public long rowsOut() {
        return rowsOut.get();
    }

    @Override
    public String toString() {
        return "RowViewExec(" + label + " | sees " + viewHeader.replace('\t', ',') + ")";
    }

    @Override
    public CloseableBatchIterator execute(ExecutionContext ctx) {
        Ahead in = new Ahead(input.execute(ctx));
        RowStep step;
        try {
            step = steps.apply(in.sample(sampleRows, cols));
        } catch (RuntimeException e) {
            in.close();
            throw e;
        }
        return filter ? new FilterIt(in, step) : new GatherIt(in, step, ctx.rowModel(), ctx.defaultBatchSize());
    }

    /**
     * The input, with the batches read to make a sample put back in front of it.
     *
     * Those batches are read once: shown to the command's factory as views, then fed to the
     * command like any others.
     */
    private static final class Ahead implements CloseableBatchIterator {
        private final CloseableBatchIterator in;
        private final ArrayDeque<RecordBatch> read = new ArrayDeque<>();

        Ahead(CloseableBatchIterator in) {
            this.in = in;
        }

        List<Row> sample(int rows, int[] cols) {
            List<Row> sample = new ArrayList<>();
            while (sample.size() < rows && in.hasNext()) {
                RecordBatch b = in.next();
                read.add(b);
                for (int r = 0; r < b.rowCount() && sample.size() < rows; r++) {
                    sample.add(new RowView(b, -1, r, -1, cols));
                }
            }
            return sample;
        }

        @Override
        public boolean hasNext() {
            return !read.isEmpty() || in.hasNext();
        }

        @Override
        public RecordBatch next() {
            if (!read.isEmpty()) return read.poll();
            return in.next();
        }

        @Override
        public void close() {
            for (RecordBatch b : read) b.close();
            read.clear();
            in.close();
        }
    }

    /** The id the command handed back with a row: its own field on a view, its last column on text. */
    private static long idOf(Row r) {
        if (r instanceof RowView v) return v.id;
        return r.colAsLong(r.numCols() - 1);
    }

    /** WHERE and TOP: each batch's survivors, as a selection over that batch. */
    private final class FilterIt implements CloseableBatchIterator {
        private final CloseableBatchIterator in;
        private final RowStep step;
        private RecordBatch pending;
        private boolean done;
        private boolean closed;
        private int batchIndex;
        private long nextId;

        FilterIt(CloseableBatchIterator in, RowStep step) {
            this.in = in;
            this.step = step;
        }

        @Override
        public boolean hasNext() {
            while (pending == null && !done) advance();
            return pending != null;
        }

        private void advance() {
            if (!in.hasNext()) {
                step.finish();
                if (!step.drain().isEmpty()) {
                    throw new IllegalStateException(label + " passed rows on after its input ended");
                }
                done = true;
                return;
            }
            RecordBatch batch = in.next();
            long base = nextId;
            int n = batch.rowCount();
            nextId += n;
            int index = batchIndex++;
            int fed = 0;
            while (fed < n && !step.wantsNoMore()) {
                step.process(new RowView(batch, index, fed, base + fed, cols));
                fed++;
            }
            List<Row> kept = step.drain();
            int[] selection = new int[kept.size()];
            for (int i = 0; i < selection.length; i++) {
                long id = idOf(kept.get(i)) - base;
                if (id < 0 || id >= n) {
                    batch.close();
                    throw new IllegalStateException(label + " passed on a row of an earlier batch,"
                            + " which a filter does not do");
                }
                selection[i] = (int) id;
            }
            if (step.wantsNoMore()) done = true;
            if (selection.length == 0) {
                batch.close();
                return;
            }
            pending = SelectionVectorBatch.of(batch, selection, selection.length);
        }

        @Override
        public RecordBatch next() {
            if (!hasNext()) throw new NoSuchElementException();
            RecordBatch b = pending;
            pending = null;
            rowsOut.addAndGet(b.rowCount());
            return b;
        }

        @Override
        public void close() {
            if (closed) return;
            closed = true;
            if (pending != null) pending.close();
            try {
                step.close();
            } finally {
                in.close();
            }
        }
    }

    /** SORT: rows handed back in the command's order, gathered from the batches they came from. */
    private final class GatherIt implements CloseableBatchIterator {
        /** Rows per output batch: the query's batch size. */
        private final int batchRows;
        private final CloseableBatchIterator in;
        private final RowStep step;
        private final RowModel model;
        private final Schema schema = input.schema();
        private final DataType[] types = BatchCopy.typesOf(schema);
        private final CopyKernel copy;
        private final boolean rowOrder;
        /** Batches with rows still to hand back, by index; null once all of a batch's rows have gone. */
        private final List<RecordBatch> held = new ArrayList<>();
        private final List<Long> firstIds = new ArrayList<>();
        private int[] remaining = new int[16];
        private final ArrayDeque<Row> ready = new ArrayDeque<>();
        private long nextId;
        private boolean inputDone;
        private boolean closed;

        GatherIt(CloseableBatchIterator in, RowStep step, RowModel model, int batchRows) {
            this.batchRows = batchRows;
            this.in = in;
            this.step = step;
            this.model = model;
            this.copy = model.kernel(CopyKernel.class).orElseGet(Kernels::genericCopy);
            this.rowOrder = model.prefersRowOrder();
        }

        @Override
        public boolean hasNext() {
            while (ready.isEmpty() && !inputDone) feed();
            return !ready.isEmpty();
        }

        private void feed() {
            if (!in.hasNext()) {
                step.finish();
                ready.addAll(step.drain());
                inputDone = true;
                return;
            }
            RecordBatch batch = in.next();
            int index = held.size();
            held.add(batch);
            firstIds.add(nextId);
            if (index >= remaining.length) remaining = Arrays.copyOf(remaining, remaining.length * 2);
            remaining[index] = batch.rowCount();
            for (int r = 0; r < batch.rowCount(); r++) {
                step.process(new RowView(batch, index, r, nextId + r, cols));
            }
            nextId += batch.rowCount();
            ready.addAll(step.drain());
        }

        @Override
        public RecordBatch next() {
            if (!hasNext()) throw new NoSuchElementException();
            int n = Math.min(batchRows, ready.size());
            try (RowModel.BatchBuilder builder = model.newBuilder(schema, n)) {
                for (int i = 0; i < n; i++) {
                    Row r = ready.poll();
                    int index;
                    int row;
                    if (r instanceof RowView v) {
                        index = v.batchIndex;
                        row = v.row;
                    } else {
                        // Read back from disk after a spill: only the id survived.
                        long id = idOf(r);
                        index = batchOf(id);
                        row = (int) (id - firstIds.get(index));
                    }
                    RecordBatch src = held.get(index);
                    if (src == null) {
                        throw new IllegalStateException(label + " handed back a row twice");
                    }
                    if (!BatchCopy.copyWhole(builder, src, row, i)) {
                        for (int c = 0; c < types.length; c++) {
                            BatchCopy.copyCell(builder, c, i, src.column(c), row, types[c], copy);
                        }
                    }
                    if (--remaining[index] == 0) {
                        src.close();
                        held.set(index, null);
                    }
                }
                RecordBatch out = builder.build(n);
                rowsOut.addAndGet(n);
                return out;
            }
        }

        /** The batch an id falls in: the last whose first id is not after it. */
        private int batchOf(long id) {
            int lo = 0;
            int hi = firstIds.size() - 1;
            while (lo < hi) {
                int mid = (lo + hi + 1) >>> 1;
                if (firstIds.get(mid) <= id) lo = mid;
                else hi = mid - 1;
            }
            return lo;
        }

        @Override
        public void close() {
            if (closed) return;
            closed = true;
            try {
                step.close();
            } finally {
                for (RecordBatch b : held) if (b != null) b.close();
                in.close();
            }
        }
    }
}
