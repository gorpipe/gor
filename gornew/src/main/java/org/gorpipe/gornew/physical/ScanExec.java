package org.gorpipe.gornew.physical;

import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.DataSource;
import org.gorpipe.gornew.api.ExecutionContext;
import org.gorpipe.gornew.api.Partition;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.Schema;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;

public final class ScanExec implements PhysicalPlan {
    private static final int PARTITION_QUEUE_CAPACITY = 4;
    private static final Object EOF = new Object();

    /** Terminal queue marker carrying the exception that ended a partition scan. */
    private record Failure(Throwable cause) {}

    private final DataSource source;
    private final List<String> projection;
    private final Schema schema;
    private final AtomicLong rowsOut = new AtomicLong();

    public ScanExec(DataSource source, List<String> projection, Schema schema) {
        this.source = source;
        this.projection = List.copyOf(projection);
        this.schema = schema;
    }

    @Override
    public Schema schema() {
        return schema;
    }

    @Override
    public CloseableBatchIterator execute(ExecutionContext ctx) {
        return execute(ctx, source);
    }

    /** A source that can be read from a position on is opened there. */
    @Override
    public CloseableBatchIterator executeFrom(ExecutionContext ctx, String chrom, int start) {
        if (!(source instanceof org.gorpipe.gornew.api.SupportsRangePushdown rp)) return null;
        DataSource ranged = rp.withRange(chrom, start, Integer.MAX_VALUE);
        return ranged == null ? null : execute(ctx, ranged);
    }

    private CloseableBatchIterator execute(ExecutionContext ctx, DataSource source) {
        List<Partition> partitions = source.partitions();
        if (partitions.size() == 1) {
            // One partition reads on a thread of its own, a batch ahead of the consumer, so that
            // reading and processing overlap rather than alternating.
            return wrap(new PrefetchingBatchIterator(
                    partitions.get(0).scan(projection, ctx.rowModel(), ctx.defaultBatchSize()),
                    ctx.queryId()));
        }
        return new ParallelDrainIterator(partitions, ctx.executor(), ctx.rowModel(),
                ctx.defaultBatchSize());
    }

    private CloseableBatchIterator wrap(CloseableBatchIterator inner) {
        return new CloseableBatchIterator() {
            @Override
            public boolean hasNext() {
                return inner.hasNext();
            }

            @Override
            public RecordBatch next() {
                RecordBatch b = inner.next();
                rowsOut.addAndGet(b.rowCount());
                return b;
            }

            @Override
            public void close() {
                inner.close();
            }
        };
    }

    private final class ParallelDrainIterator implements CloseableBatchIterator {
        private final List<BlockingQueue<Object>> queues;
        private final List<Future<?>> futures;
        private final int partitionCount;
        private int cur = 0;
        private RecordBatch pending;
        private volatile boolean closed = false;

        private final org.gorpipe.gornew.api.RowModel model;
        private final int batchRows;

        ParallelDrainIterator(List<Partition> partitions, ExecutorService executor,
                              org.gorpipe.gornew.api.RowModel model, int batchRows) {
            this.model = model;
            this.batchRows = batchRows;
            this.partitionCount = partitions.size();
            this.queues = new ArrayList<>(partitionCount);
            this.futures = new ArrayList<>(partitionCount);
            for (int i = 0; i < partitionCount; i++) {
                queues.add(new ArrayBlockingQueue<>(PARTITION_QUEUE_CAPACITY));
            }
            for (int i = 0; i < partitionCount; i++) {
                final int idx = i;
                final Partition p = partitions.get(i);
                futures.add(executor.submit(() -> produce(p, queues.get(idx))));
            }
        }

        private void produce(Partition p, BlockingQueue<Object> queue) {
            Object terminal = EOF;
            try (CloseableBatchIterator it = p.scan(projection, model, batchRows)) {
                while (it.hasNext()) {
                    if (closed) return;
                    RecordBatch b = it.next();
                    while (!queue.offer(b)) {
                        if (closed) return;
                        Thread.sleep(1);
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Throwable e) {
                terminal = new Failure(e);
            }
            // The terminal marker has to reach the consumer, so keep retrying while the queue is
            // full instead of dropping it — a dropped marker leaves the consumer blocked on take()
            // against a queue no producer is feeding any more.
            while (!queue.offer(terminal)) {
                if (closed) return;
                try {
                    Thread.sleep(1);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }

        @Override
        public boolean hasNext() {
            ensurePending();
            return pending != null;
        }

        @Override
        public RecordBatch next() {
            ensurePending();
            if (pending == null) throw new NoSuchElementException();
            RecordBatch b = pending;
            pending = null;
            rowsOut.addAndGet(b.rowCount());
            return b;
        }

        private void ensurePending() {
            while (pending == null && cur < partitionCount) {
                Object item;
                try {
                    item = queues.get(cur).take();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException("Interrupted while draining partition " + cur, e);
                }
                if (item == EOF) {
                    cur++;
                } else if (item instanceof Failure f) {
                    throw new RuntimeException("Partition " + cur + " failed", f.cause());
                } else {
                    pending = (RecordBatch) item;
                }
            }
        }

        @Override
        public void close() {
            if (closed) return;
            closed = true;
            for (Future<?> f : futures) f.cancel(true);
            // A batch that was produced but never consumed still holds its buffers. Under the
            // Arrow model an unreleased buffer fails the query when the allocator closes, so
            // whatever is left in the queues has to go — including the one held as pending.
            if (pending != null) {
                pending.close();
                pending = null;
            }
            for (BlockingQueue<Object> queue : queues) {
                for (Object item : queue) {
                    if (item instanceof RecordBatch b) b.close();
                }
                queue.clear();
            }
        }
    }

    @Override
    public List<PhysicalPlan> children() {
        return Collections.emptyList();
    }

    @Override
    public long rowsOut() {
        return rowsOut.get();
    }

    @Override
    public String toString() {
        return "ScanExec(projection=" + projection + ")";
    }
}
