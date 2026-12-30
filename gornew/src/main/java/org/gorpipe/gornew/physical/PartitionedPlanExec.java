package org.gorpipe.gornew.physical;

import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.ExecutionContext;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.Schema;

import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Runs a list of sub-plans in parallel via the context's ExecutorService and drains them in order.
 *
 * Used by PGOR: each chromosome becomes a sub-plan whose root is a single-partition Scan; the per-chr
 * downstream pipeline (top, where, calc, ...) is applied independently. The drain order matches the
 * sub-plan order, which by construction is chromosome-sorted, so the output is genomically ordered
 * across partitions.
 */
public final class PartitionedPlanExec implements PhysicalPlan {
    private static final int QUEUE_CAPACITY = 4;
    private static final Object EOF = new Object();

    /** Terminal queue marker carrying the exception that ended a sub-plan. */
    private record Failure(Throwable cause) {}

    private final List<PhysicalPlan> subPlans;
    private final Schema schema;
    private final AtomicLong rowsOut = new AtomicLong();

    public PartitionedPlanExec(List<PhysicalPlan> subPlans, Schema schema) {
        if (subPlans.isEmpty()) throw new IllegalArgumentException("PartitionedPlanExec needs at least one sub-plan");
        this.subPlans = List.copyOf(subPlans);
        this.schema = schema;
    }

    @Override
    public Schema schema() {
        return schema;
    }

    @Override
    public CloseableBatchIterator execute(ExecutionContext ctx) {
        return new ParallelDrain(subPlans, ctx);
    }

    @Override
    public List<PhysicalPlan> children() {
        return subPlans;
    }

    @Override
    public long rowsOut() {
        return rowsOut.get();
    }

    @Override
    public String toString() {
        return "PartitionedPlanExec(" + subPlans.size() + " sub-plans)";
    }

    private final class ParallelDrain implements CloseableBatchIterator {
        private final List<BlockingQueue<Object>> queues;
        private final List<Future<?>> futures;
        private final int count;
        private int cur = 0;
        private RecordBatch pending;
        private volatile boolean closed = false;

        ParallelDrain(List<PhysicalPlan> plans, ExecutionContext ctx) {
            this.count = plans.size();
            this.queues = new ArrayList<>(count);
            this.futures = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                queues.add(new ArrayBlockingQueue<>(QUEUE_CAPACITY));
            }
            ExecutorService exec = ctx.executor();
            for (int i = 0; i < count; i++) {
                final PhysicalPlan p = plans.get(i);
                final int idx = i;
                futures.add(exec.submit(() -> produce(p, queues.get(idx), ctx)));
            }
        }

        private void produce(PhysicalPlan p, BlockingQueue<Object> queue, ExecutionContext ctx) {
            Object terminal = EOF;
            try (CloseableBatchIterator it = p.execute(ctx)) {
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
            while (pending == null && cur < count) {
                Object item;
                try {
                    item = queues.get(cur).take();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Interrupted draining sub-plan " + cur, e);
                }
                if (item == EOF) {
                    cur++;
                } else if (item instanceof Failure f) {
                    throw new IllegalStateException("Sub-plan " + cur + " failed", f.cause());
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
        }
    }
}
