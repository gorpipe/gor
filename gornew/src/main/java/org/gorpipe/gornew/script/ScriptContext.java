package org.gorpipe.gornew.script;

import org.gorpipe.gornew.api.DataSource;
import org.gorpipe.gornew.api.ExecutionContext;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

public final class ScriptContext implements ExecutionContext {
    private final ExecutionContext delegate;
    private final Map<String, DataSource> namedTables = new HashMap<>();

    public ScriptContext(ExecutionContext delegate) {
        this.delegate = delegate;
    }

    public ExecutionContext base() { return delegate; }

    public java.nio.file.Path cacheDir() {
        ExecutionContext b = base();
        if (b instanceof org.gorpipe.gornew.execution.SimpleContext sc) return sc.cacheDir();
        return null;
    }

    public void register(String name, DataSource source) {
        namedTables.put(name, source);
    }

    /** The file a CREATE was written to, if {@code name} is one written to a file. */
    public java.util.Optional<Path> namedFile(String name) {
        return namedTables.get(name) instanceof org.gorpipe.gornew.sources.TsvFileDataSource t && t.file() != null
                ? java.util.Optional.of(t.file()) : java.util.Optional.empty();
    }

    /**
     * Forwards the row model, so a script runs under the model the query selected.
     *
     * Every default method on ExecutionContext has to be forwarded here. Leaving one out is
     * invisible — the default answers plausibly — and it silently ignored --row-model for every
     * CREATE block until a benchmark showed both models allocating identically.
     */
    @Override
    public org.gorpipe.gornew.api.RowModel rowModel() {
        return delegate.rowModel();
    }

    @Override
    public String securityContext() {
        return delegate.securityContext();
    }

    @Override
    public java.util.Map<String, Integer> chromosomeSizes() {
        return delegate.chromosomeSizes();
    }

    @Override
    public java.util.Set<String> asOld() {
        return delegate.asOld();
    }

    @Override
    public boolean fuseOld() {
        return delegate.fuseOld();
    }

    @Override
    public int defaultBatchSize() {
        return delegate.defaultBatchSize();
    }

    @Override
    public Path projectRoot() {
        return delegate.projectRoot();
    }

    @Override
    public int parallelism() {
        return delegate.parallelism();
    }

    @Override
    public String queryId() {
        return delegate.queryId();
    }

    @Override
    public java.util.concurrent.ExecutorService executor() {
        return delegate.executor();
    }

    @Override
    public DataSource open(String path) {
        String trimmed = path.trim();
        if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
            String name = trimmed.substring(1, trimmed.length() - 1);
            DataSource src = namedTables.get(name);
            if (src == null) throw new IllegalArgumentException("Unknown named table: [" + name + "]");
            return src;
        }
        return delegate.open(path);
    }

    @Override
    public void close() {
        delegate.close();
    }
}
