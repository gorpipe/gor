package org.gorpipe.gornew.physical;

import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.RecordBatch;

import java.util.NoSuchElementException;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Reads one batch ahead of the consumer, on a thread of its own.
 *
 * A single-partition scan used to read, parse and hand over a batch, then sit idle while the rest
 * of the pipeline consumed it, then read the next — so a query's wall clock was the sum of reading
 * and processing. Old gorpipe overlaps the two: it reads on a {@code ReaderThread} while the pipe
 * steps consume, which is most of why it finishes a wide text scan in less than half gornew's time
 * despite doing the same work.
 *
 * One batch ahead, not more: the point is to keep the reader busy while the consumer works, and a
 * deeper queue mainly means more parsing thrown away when a query stops early — {@code top 100}
 * wants the first batch and nothing else.
 *
 * <h2>Threads and ownership</h2>
 * A dedicated thread rather than the query's executor, which may have only one thread and is
 * already committed to partition producers; a scan that borrowed from it could deadlock against
 * another scan in the same plan. The batch is built on this thread and consumed on the caller's,
 * which is safe for both row models — Arrow's allocator is thread-safe and its buffers are not
 * thread-affine — with the queue handing over the batch, and its ownership, exactly once.
 *
 * Closing releases whatever is still queued: a batch nobody consumed still holds buffers, and
 * under Arrow an unreleased buffer fails the query at the end rather than going unnoticed.
 */
final class PrefetchingBatchIterator implements CloseableBatchIterator {

    /** Terminal marker: end of input, or the failure that ended it. */
    private static final Object EOF = new Object();

    /** How long a stopping reader is given to finish its batch before being interrupted. */
    private static final long STOP_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(30);

    private record Failure(Throwable cause) {}

    private final CloseableBatchIterator inner;
    private final String queryId;
    /**
     * One batch in the queue, one in the producer's hands.
     *
     * Deeper buys nothing — the reader only has to stay a batch ahead — and costs reading that a
     * query stopping early throws away.
     */
    private final BlockingQueue<Object> queue = new ArrayBlockingQueue<>(1);
    private Thread producer;
    private volatile boolean closed;
    private RecordBatch pending;
    private boolean done;
    /** How many batches the consumer has taken, until the reader thread takes over. */
    private int served;

    PrefetchingBatchIterator(CloseableBatchIterator inner, String queryId) {
        this.inner = inner;
        this.queryId = queryId;
    }

    /**
     * The reader thread starts once a second batch is asked for.
     *
     * A query that wants one batch and stops — {@code top 100} — should not pay for a thread or
     * for reading ahead of itself, and starting eagerly cost it both. Everything that reads more
     * than one batch gets the overlap from the second onwards, which is all of it that matters.
     */
    private void startProducer() {
        producer = new Thread(this::produce, "gornew-" + queryId + "-prefetch");
        producer.setDaemon(true);
        producer.start();
    }

    private void produce() {
        Object terminal = EOF;
        // Held while it is being handed over: an interrupt at that moment — a query that stopped
        // early — must not drop it, because a batch nobody closes is a leaked buffer.
        RecordBatch inFlight = null;
        try {
            while (inner.hasNext()) {
                if (closed) break;
                inFlight = inner.next();
                // put() blocks until the consumer has room, which is what paces the reader; a
                // close while we are blocked shows up as an interrupt.
                queue.put(inFlight);
                inFlight = null;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Throwable t) {
            terminal = new Failure(t);
        } finally {
            if (inFlight != null) inFlight.close();
        }
        if (Thread.currentThread().isInterrupted()) return;
        try {
            queue.put(terminal);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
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
        RecordBatch batch = pending;
        pending = null;
        served++;
        return batch;
    }

    private void ensurePending() {
        if (pending != null || done || closed) return;
        if (producer == null) {
            // Still reading on the caller's thread: serve the first batch directly, and hand over
            // to the reader thread when a second one is wanted.
            if (served == 0) {
                if (!inner.hasNext()) {
                    done = true;
                    return;
                }
                pending = inner.next();
                return;
            }
            startProducer();
        }
        Object item;
        try {
            item = queue.take();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted waiting for a batch", e);
        }
        if (item == EOF) {
            done = true;
        } else if (item instanceof Failure f) {
            done = true;
            throw f.cause() instanceof RuntimeException r ? r
                    : new IllegalStateException("Scan failed", f.cause());
        } else {
            pending = (RecordBatch) item;
        }
    }

    /**
     * Stops the reader and releases everything it read but nobody consumed.
     *
     * The reader is asked to stop, not interrupted. Interrupting it was the obvious way to end a
     * query that stopped early, and it corrupted the Arrow file reader: an interrupt lands inside
     * a channel read, the IPC message being loaded is left holding its buffers, and neither the
     * reader's own close — which then throws — nor the batch it was filling frees them, so the
     * allocator failed the query on buffers nothing could reach. The producer checks the flag
     * between batches instead, so it finishes the one in its hands and exits, which costs at most
     * one batch of reading.
     *
     * Draining while waiting is what lets it exit: a producer blocked handing a batch over cannot
     * see the flag until the queue has room.
     */
    @Override
    public void close() {
        if (closed) return;
        closed = true;
        if (pending != null) {
            pending.close();
            pending = null;
        }
        if (producer == null) {
            // Never handed over, so nothing is in flight.
            inner.close();
            return;
        }
        long deadline = System.nanoTime() + STOP_TIMEOUT_NANOS;
        while (producer.isAlive()) {
            try {
                // A short poll: this is the shutdown path of a query that stopped early, so the
                // wait itself is on the clock — polling every twenty milliseconds put thirty of
                // them into "top 100".
                Object item = queue.poll(1, TimeUnit.MILLISECONDS);
                if (item instanceof RecordBatch b) b.close();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            if (System.nanoTime() > deadline) {
                // A reader that will not come back: interrupt as a last resort and accept that
                // its buffers may be lost, which is better than hanging the query.
                producer.interrupt();
                break;
            }
        }
        for (Object item : queue) {
            if (item instanceof RecordBatch b) b.close();
        }
        queue.clear();
        inner.close();
    }
}
