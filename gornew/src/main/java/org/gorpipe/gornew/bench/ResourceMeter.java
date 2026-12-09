package org.gorpipe.gornew.bench;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.util.HashMap;
import java.util.Map;

/**
 * Measures what a piece of work cost across every thread it used: heap allocated, and CPU time
 * burned.
 *
 * <h2>Why it is not simply a counter read</h2>
 * Before Java 21 the only counters available are per thread — and a per-thread counter is
 * unreadable once its thread has exited. Both engines do
 * their reading on threads the caller does not own: gornew on its executor pool, the old engine on
 * a {@code ReaderThread} that exits when the query does. Reading the threads at the end of a run
 * therefore missed most of what a query cost, and an earlier attempt that summed the absolute
 * totals of pool threads by name charged one query for threads a previous query had left behind.
 *
 * <h2>How</h2>
 * A daemon sampler polls every live thread's counters while the work runs, keeping the last value
 * it saw for each. Both counters are monotonic per thread, so the last value seen is the highest,
 * and a thread that exits still contributes what it had accumulated when it was last polled — the
 * undercount is bounded by one sampling interval of that thread's work. Threads present when the
 * meter started contribute their delta; threads that appeared during the run contribute their whole
 * total.
 *
 * <h2>Heap from the JVM's own total</h2>
 * Sampling still misses a thread that starts and exits between two polls, and old gorpipe's PGOR
 * runs each chromosome on such a thread: its partitions' reading went almost entirely uncounted,
 * so a parallel query appeared to cost less than the same query on one thread. Where the JVM keeps
 * a total over every thread, exited ones included ({@code getTotalThreadAllocatedBytes}, from
 * Java 21), heap is taken from that, less what the sampler itself allocated. CPU time has no such
 * total and is still sampled.
 *
 * <h2>What it cannot separate</h2>
 * The sampler excludes itself, but anything else in the JVM active during the window is counted:
 * a background thread left running by earlier work inflates whatever is measured next. That is why
 * the benchmark takes the <em>minimum</em> across iterations rather than the mean — contamination
 * only ever adds — and why the suite runs in a JVM of its own.
 */
public final class ResourceMeter implements AutoCloseable {

    private static final long SAMPLE_INTERVAL_MILLIS = 2;

    /** What one run cost. Either figure is -1 where the JVM does not report it. */
    public record Usage(long heapBytes, long cpuNanos) {}

    private final ThreadMXBean bean;
    private final com.sun.management.ThreadMXBean sun;
    private final boolean cpuSupported;
    private final Map<Long, long[]> before = new HashMap<>();
    private final Map<Long, long[]> lastSeen = new HashMap<>();
    private final Thread sampler;
    private volatile boolean running = true;
    private long samplerId;
    /** The JVM's total allocated bytes when the meter started; -1 where it keeps no total. */
    private final long totalBefore;

    private ResourceMeter(ThreadMXBean bean, com.sun.management.ThreadMXBean sun) {
        this.bean = bean;
        this.sun = sun;
        this.cpuSupported = sun != null && bean.isThreadCpuTimeSupported() && bean.isThreadCpuTimeEnabled();
        this.totalBefore = sun == null ? -1 : totalAllocated(sun);
        if (sun != null) {
            synchronized (lastSeen) {
                sample(before);
                for (var e : before.entrySet()) lastSeen.put(e.getKey(), e.getValue().clone());
            }
        }
        this.sampler = sun == null ? null : startSampler();
    }

    /** Starts measuring. Close it, or call {@link #usage()}, to stop. */
    public static ResourceMeter start() {
        var bean = ManagementFactory.getThreadMXBean();
        com.sun.management.ThreadMXBean sun =
                bean instanceof com.sun.management.ThreadMXBean s && s.isThreadAllocatedMemorySupported()
                        ? s : null;
        return new ResourceMeter(bean, sun);
    }

    /**
     * What has been used since {@link #start()}. Stops the sampler; calling it again returns the
     * same figures.
     */
    public Usage usage() {
        if (sun == null) return new Usage(-1, -1);
        stopSampler();
        long heap = 0;
        long cpu = 0;
        synchronized (lastSeen) {
            // One last poll, so work done since the sampler's final tick is not lost.
            sample(lastSeen);
            for (var e : lastSeen.entrySet()) {
                if (e.getKey() == samplerId) continue;
                long[] start = before.get(e.getKey());
                heap += e.getValue()[0] - (start == null ? 0 : start[0]);
                cpu += e.getValue()[1] - (start == null ? 0 : start[1]);
            }
            long total = totalBefore < 0 ? -1 : totalAllocated(sun);
            if (total >= 0) {
                long[] samplerSeen = lastSeen.get(samplerId);
                heap = total - totalBefore - (samplerSeen == null ? 0 : samplerSeen[0]);
            }
        }
        return new Usage(heap, cpuSupported ? cpu : -1);
    }

    @Override
    public void close() {
        stopSampler();
    }

    private Thread startSampler() {
        Thread t = new Thread(() -> {
            while (running) {
                synchronized (lastSeen) {
                    sample(lastSeen);
                }
                try {
                    Thread.sleep(SAMPLE_INTERVAL_MILLIS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }, "gornew-resource-sampler");
        t.setDaemon(true);
        // The id exists from construction, so it is known before the thread can record itself.
        samplerId = threadId(t);
        t.start();
        return t;
    }

    private void stopSampler() {
        if (sampler == null || !running) return;
        running = false;
        sampler.interrupt();
        try {
            sampler.join(1000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Records the current counters of every live thread, keeping the highest seen. */
    private void sample(Map<Long, long[]> into) {
        long[] ids = bean.getAllThreadIds();
        long[] heap = sun.getThreadAllocatedBytes(ids);
        long[] cpu = cpuSupported ? sun.getThreadCpuTime(ids) : null;
        for (int i = 0; i < ids.length; i++) {
            if (heap[i] < 0) continue;
            long cpuValue = cpu == null || cpu[i] < 0 ? 0 : cpu[i];
            long[] seen = into.get(ids[i]);
            if (seen == null) {
                into.put(ids[i], new long[]{heap[i], cpuValue});
            } else {
                if (heap[i] > seen[0]) seen[0] = heap[i];
                if (cpuValue > seen[1]) seen[1] = cpuValue;
            }
        }
    }

    /** Bytes allocated by every thread the JVM has run, exited ones included; -1 if not kept. */
    private static long totalAllocated(com.sun.management.ThreadMXBean sun) {
        try {
            return sun.getTotalThreadAllocatedBytes();
        } catch (UnsupportedOperationException e) {
            return -1;
        }
    }

    @SuppressWarnings("deprecation") // Thread.threadId() replaces getId() only from Java 19.
    private static long threadId(Thread t) {
        return t.getId();
    }
}
