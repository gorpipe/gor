package org.gorpipe.gornew.execution;

import org.gorpipe.gor.auth.GorAuth;
import org.gorpipe.gornew.adapters.OldSessionBridge;
import org.gorpipe.gornew.api.DataSource;
import org.gorpipe.gornew.api.ExecutionContext;

import java.nio.file.Path;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public final class SimpleContext implements ExecutionContext {
    private final Path projectRoot;
    private final int parallelism;
    private final String queryId;
    private final OldSessionBridge bridge;
    private final ExecutorService executor;
    private final Map<String, String> vars = new HashMap<>();
    private java.nio.file.Path cacheDir = null;
    private GorAuth auth = null;

    public SimpleContext(Path projectRoot, int parallelism, String queryId) {
        this.projectRoot = projectRoot;
        this.parallelism = parallelism;
        this.queryId = queryId;
        this.bridge = OldSessionBridge.open(projectRoot);
        this.executor = newExecutor(parallelism, queryId);
    }

    private static ExecutorService newExecutor(int parallelism, String queryId) {
        AtomicInteger counter = new AtomicInteger();
        ThreadFactory tf = r -> {
            Thread t = new Thread(r, "gornew-" + queryId + "-" + counter.incrementAndGet());
            t.setDaemon(true);
            return t;
        };
        return Executors.newFixedThreadPool(Math.max(1, parallelism), tf);
    }

    @Override
    public Path projectRoot() {
        return projectRoot;
    }

    @Override
    public int parallelism() {
        return parallelism;
    }

    @Override
    public String queryId() {
        return queryId;
    }

    @Override
    public DataSource open(String path) {
        if (auth != null) {
            return bridge.openDataSourceWithAuth(path, auth);
        }
        return bridge.openDataSource(path);
    }

    public void setAuth(GorAuth auth) {
        this.auth = auth;
    }

    @Override
    public Optional<GorAuth> auth() {
        return Optional.ofNullable(auth);
    }

    @Override
    public ExecutorService executor() {
        return executor;
    }

    public void setVariable(String name, String value) { vars.put(name, value); }

    public Map<String, String> variables() { return Collections.unmodifiableMap(vars); }

    public void setCacheDir(java.nio.file.Path dir) { this.cacheDir = dir; }

    public java.nio.file.Path cacheDir() { return cacheDir; }

    @Override
    public void close() {
        executor.shutdown();
        try {
            executor.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        bridge.close();
    }
}
