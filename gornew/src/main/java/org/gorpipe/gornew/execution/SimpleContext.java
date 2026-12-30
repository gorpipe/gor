package org.gorpipe.gornew.execution;

import org.gorpipe.gornew.adapters.OldSessionBridge;
import org.gorpipe.gornew.api.DataSource;
import org.gorpipe.gornew.api.ExecutionContext;

import java.nio.file.Path;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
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
    private String securityContext = "";
    private org.gorpipe.gornew.api.RowModel rowModel = org.gorpipe.gornew.api.RowModels.defaultModel();
    private int batchRows = org.gorpipe.gornew.api.Batches.rows();
    private java.util.Set<String> asOld = org.gorpipe.gornew.api.RunAsOld.processDefault();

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
        if (!securityContext.isEmpty()) {
            return bridge.openDataSourceWithSecurityContext(path, securityContext);
        }
        return bridge.openDataSource(path);
    }

    /**
     * Sets the security context passed to adapter-routed drivers — the same string the old CLI
     * takes as {@code --securityContext}. This is what actually carries credentials; it is
     * stamped onto every SourceReference the session's FileReader builds.
     */
    public void setSecurityContext(String securityContext) {
        this.securityContext = securityContext == null ? "" : securityContext;
    }

    @Override
    public String securityContext() {
        return securityContext;
    }

    @Override
    public ExecutorService executor() {
        return executor;
    }

    public void setVariable(String name, String value) { vars.put(name, value); }

    public Map<String, String> variables() { return Collections.unmodifiableMap(vars); }

    /** Selects the row model for this query, as {@code --row-model} does on the CLI. */
    public void setRowModel(org.gorpipe.gornew.api.RowModel rowModel) {
        this.rowModel = rowModel;
    }

    @Override
    public org.gorpipe.gornew.api.RowModel rowModel() { return rowModel; }

    /** Sets how many rows this query's batches hold, as {@code --batch-size} does on the CLI. */
    public void setBatchSize(int rows) {
        if (rows < 1) throw new IllegalArgumentException("Batch size must be at least 1, got " + rows);
        this.batchRows = rows;
    }

    @Override
    public int defaultBatchSize() { return batchRows; }

    /** Runs these native commands on old gorpipe instead, as {@code --as-old} does on the CLI. */
    public void setAsOld(java.util.Set<String> commands) {
        this.asOld = commands == null ? org.gorpipe.gornew.api.RunAsOld.NONE : java.util.Set.copyOf(commands);
    }

    @Override
    public java.util.Set<String> asOld() { return asOld; }

    private boolean fuseOld = FUSE_OLD_DEFAULT;

    /** Whether adjacent old steps run as one old pipeline, as {@code --fuse-old} sets on the CLI. */
    public void setFuseOld(boolean fuse) { this.fuseOld = fuse; }

    @Override
    public boolean fuseOld() { return fuseOld; }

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
        // A model with per-query resources (Arrow's allocator) is released here. Arrow refuses to
        // close while any batch is still open, so a leak fails the query rather than going unseen.
        rowModel.close();
        bridge.close();
    }
}
