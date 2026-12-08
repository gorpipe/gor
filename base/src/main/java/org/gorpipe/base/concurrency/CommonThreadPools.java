package org.gorpipe.base.concurrency;

import java.util.concurrent.Callable;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinWorkerThread;
import java.util.concurrent.TimeUnit;

public class CommonThreadPools {

    // See: java/util/concurrent/ForkJoinPool.java
    public static final ForkJoinPool seekThreadPool = new ForkJoinPool(
            Runtime.getRuntime().availableProcessors(),  // Same as default.
            ForkJoinPool.defaultForkJoinWorkerThreadFactory,  // Same as default.
            null,  // Same as default.
            false,  // Same as default.
            16,  // Defaults to the same as parallelism.
            256,  // Same as default.
            1,  // Same as default.
            p -> true,  // Set to true, so we don't throw error if pool exhausted, instead we wait.
            60,        // Same as default
            TimeUnit.SECONDS);      // Same as default


    /**
     * Run {@code task} in {@link #seekThreadPool}.  When already on one of its worker threads (a source opened inside
     * another source, such as a dictionary entry) the task runs on the calling worker, so parallel streams in it fork
     * into the same pool instead of the worker blocking on a nested submit.
     */
    public static <T> T runInSeekPool(Callable<T> task) throws Exception {
        if (Thread.currentThread() instanceof ForkJoinWorkerThread worker && worker.getPool() == seekThreadPool) {
            return task.call();
        }
        return seekThreadPool.submit(task).get();
    }
}
