package org.gorpipe.gornew.api;

import java.nio.file.Path;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public interface ExecutionContext extends AutoCloseable {
    Path projectRoot();

    int parallelism();

    String queryId();

    DataSource open(String path);

    /**
     * Security context handed to adapter-routed storage drivers, empty when none. This is the
     * string form the drivers actually read (via the session's FileReader), not a GorAuth — a
     * GorAuth is a server-side factory for auth info and never reaches a SourceReference.
     */
    default String securityContext() {
        return "";
    }

    default int defaultBatchSize() {
        return 1024;
    }

    default ExecutorService executor() {
        return Executors.newSingleThreadExecutor();
    }

    @Override
    default void close() {}
}
