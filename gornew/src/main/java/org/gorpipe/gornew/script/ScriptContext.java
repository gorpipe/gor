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
