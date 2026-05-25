package org.gorpipe.gornew.api;

import org.gorpipe.gor.auth.GorAuth;

import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public interface ExecutionContext extends AutoCloseable {
    Path projectRoot();

    int parallelism();

    String queryId();

    DataSource open(String path);

    default Optional<GorAuth> auth() {
        return Optional.empty();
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
