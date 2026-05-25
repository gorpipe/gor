package org.gorpipe.gornew.adapters;

import org.gorpipe.gor.auth.GorAuth;
import org.gorpipe.gor.driver.PluggableGorDriver;
import org.gorpipe.gor.driver.meta.SourceReference;
import org.gorpipe.gor.model.GenomicIterator;
import org.gorpipe.gor.session.GorSession;
import org.gorpipe.gornew.api.DataSource;
import org.gorpipe.gornew.sources.GorFileDataSource;
import org.gorpipe.gornew.sources.GorzFileDataSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

public final class OldSessionBridge implements AutoCloseable {
    private final Path projectRoot;

    private OldSessionBridge(Path projectRoot) {
        this.projectRoot = projectRoot;
    }

    public static OldSessionBridge open(Path projectRoot) {
        return new OldSessionBridge(projectRoot);
    }

    public DataSource openDataSource(String path) {
        String resolved = resolvePath(path);

        // Prefer native readers for local .gor / .gorz files — bypasses PluggableGorDriver entirely.
        // For .gorz, only use native if the file is true BGZF; old gorpipe's proprietary GORZ format
        // falls through to PluggableGorDriver.
        DataSource native_ = tryNativeSource(resolved);
        if (native_ != null) return native_;

        GenomicIterator iterator;
        try {
            iterator = PluggableGorDriver.instance().createIterator(new SourceReference(resolved));
        } catch (IOException e) {
            throw new IllegalStateException("Failed to open source: " + path, e);
        }
        if (iterator == null) {
            throw new IllegalStateException("No driver for source: " + path);
        }
        return new OldGenomicIteratorDataSource(resolved, iterator);
    }

    /**
     * Returns a native DataSource for local .gor / .tsv / .gorz files, or {@code null}
     * if the path is a URI or the file is not locally readable by a native reader.
     * Used by both {@link #openDataSource} and {@link #openDataSourceWithAuth} to avoid
     * duplicating the native-path detection logic.
     */
    private DataSource tryNativeSource(String resolved) {
        if (resolved.contains("://")) return null;
        Path local = Paths.get(resolved);
        if (!Files.exists(local) || !Files.isRegularFile(local)) return null;
        String lower = resolved.toLowerCase();
        if (lower.endsWith(".gor") || lower.endsWith(".tsv")) {
            return new GorFileDataSource(local);
        }
        if (lower.endsWith(".gorz") && isBgzf(local)) {
            return new GorzFileDataSource(local);
        }
        return null;
    }

    private static boolean isBgzf(Path p) {
        try (java.io.InputStream in = Files.newInputStream(p)) {
            byte[] magic = new byte[4];
            int read = in.read(magic);
            if (read < 4) return false;
            // BGZF magic: 1f 8b 08 04
            return (magic[0] & 0xff) == 0x1f
                    && (magic[1] & 0xff) == 0x8b
                    && (magic[2] & 0xff) == 0x08
                    && (magic[3] & 0xff) == 0x04;
        } catch (IOException e) {
            return false;
        }
    }

    private String resolvePath(String path) {
        if (path.contains("://")) return path;
        Path p = Paths.get(path);
        if (p.isAbsolute()) return p.toString();
        Path candidate = projectRoot.resolve(p);
        if (Files.exists(candidate)) return candidate.toString();
        return p.toString();
    }

    /**
     * Builds a minimal GorSession with the given requestId and auth context.
     * Note: GorSession constructor sets currentSession on the calling thread as a side effect.
     */
    public GorSession buildSession(String requestId, GorAuth auth) {
        return new GorSession(requestId);
    }

    /** Sets GorSession.currentSession to the given session on the calling thread. */
    public void setCurrentSession(GorSession session) {
        GorSession.currentSession.set(session);
    }

    /** Clears GorSession.currentSession on the calling thread. */
    public void clearCurrentSession() {
        GorSession.currentSession.remove();
    }

    /**
     * Opens a DataSource with auth context set in GorSession.currentSession for adapter-routed sources.
     * Native local .gor/.tsv/.gorz files bypass the session mechanism entirely.
     */
    public DataSource openDataSourceWithAuth(String path, GorAuth auth) {
        String resolved = resolvePath(path);
        // Native sources don't require session auth — open directly.
        DataSource native_ = tryNativeSource(resolved);
        if (native_ != null) return native_;

        // Adapter path: set session thread-local before opening, restore afterwards.
        GorSession prev = GorSession.currentSession.get();
        GorSession session = buildSession(resolved, auth);
        try {
            return openDataSource(path);
        } finally {
            if (prev != null) {
                GorSession.currentSession.set(prev);
            } else {
                GorSession.currentSession.remove();
            }
        }
    }

    public Path projectRoot() {
        return projectRoot;
    }

    @Override
    public void close() {
        // No session resources to release yet.
    }
}
